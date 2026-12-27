package net.jasperfx.spikes.sequences

import net.jasperfx.events.StreamAction
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.events.AppendEvents
import net.jasperfx.marten.events.InsertEvent
import net.jasperfx.marten.DocumentTracking
import net.jasperfx.marten.sessions.IdentityMap
import net.jasperfx.marten.sessions.SessionCore
import net.jasperfx.marten.sessions.SessionImpl
import net.jasperfx.marten.sessions.SessionLifetime
import net.jasperfx.weasel.AggregateFailureException
import net.jasperfx.weasel.AttemptContext
import net.jasperfx.weasel.BatchExecutor
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.ConnectionWork
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.OperationPage
import net.jasperfx.weasel.OwnedTransactions
import net.jasperfx.weasel.RetryPolicy
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.UnitOfWork
import net.jasperfx.weasel.runWrite
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

/** The ways to send a save's page that #54 compares. */
enum class Way {
    /** `BatchExecutor.executePage`, unchanged. */
    TODAY,

    /** Every page with events through [AnswerHandlerExecutor]. */
    HANDLER,

    /** [HANDLER] only where a statement stands behind the first append, and [TODAY] elsewhere: with none there, a refusal leaves nothing unknown. */
    HANDLER_WHEN_BEHIND,

    /** Public JDBC only: the server tells each number in a notice, which the driver keeps when the statement fails. */
    NOTICE,

    /** The appends in a round trip of their own, ahead of the rest. */
    SPLIT,
}

/** What an experiment learned of one attempt that failed: the numbers the attempt is known to have drawn. */
class FailedAttempt(@JvmField val attempt: Int, @JvmField val known: List<Long>, @JvmField val failure: Throwable)

/**
 * One store's sessions with the save's execution replaced (#54). Everything else of a save is the store's own: the
 * session, its preparation, the retry rules, the transaction, and the tombstones it queues for the numbers its events
 * carry when the save has failed.
 */
class SequenceStudy(
    private val store: DocumentStore,
    dataSource: DataSource,
    private val way: Way,
    rollbackInsteadOfCommit: Boolean = false,
) {
    private val transactions = OwnedTransactions(dataSource).also { it.rollbackInsteadOfCommit = rollbackInsteadOfCommit }
    private val today = BatchExecutor(transactions, store.writePolicy)
    val handler = AnswerHandlerExecutor(today)

    /** Called with the failing attempt's connection after its rollback: where a way that asks the server later asks. */
    var afterRollback: ((Connection, FailedAttempt) -> Unit)? = null

    /** Every attempt that failed, those a retry replaced included. */
    val failedAttempts = ConcurrentLinkedQueue<FailedAttempt>()

    /** False in the benchmarks: nothing is recorded there. */
    var record = true

    fun session(tenantId: String? = null): DocumentSession {
        val options = if (tenantId == null) SessionOptions.DEFAULTS else SessionOptions.forTenant(tenantId)
        val own = (store.lightweightSession(options) as SessionImpl)
        val lifetime = StudiedLifetime(own.core.lifetime, store.options.commandTimeout.toMillis())
        return SessionImpl(SessionCore(store, options, DocumentTracking.NONE, lifetime), own.tenantId, IdentityMap(), null)
    }

    private inner class StudiedLifetime(private val own: SessionLifetime, private val timeoutMillis: Long) : SessionLifetime by own {
        private val ctx = AttemptContext()

        override fun commit(unitOfWork: UnitOfWork) {
            when (way) {
                Way.NOTICE -> asNotices(unitOfWork) { run(it) }
                Way.SPLIT -> split(unitOfWork) { first, second -> run(first, second) }
                else -> run(unitOfWork)
            }
        }

        private fun run(vararg units: UnitOfWork) {
            ctx.reset(ownsTransaction = true)
            store.writePolicy.runWrite(ctx) { attempt ->
                transactions.inTransaction(ctx, attempt, ConnectionWork { connection ->
                    if (record) for (unit in units) forget(unit)
                    ctx.sentWrites = true
                    try {
                        for (unit in units) pages(connection, unit)
                    } catch (e: Exception) {
                        if (record) {
                            val failed = FailedAttempt(attempt, units.flatMap(::sequencesOf), e)
                            failedAttempts.add(failed)
                            afterRollback?.let { connection.rollback(); it(connection, failed); connection.rollback() }
                        }
                        throw e
                    }
                    null
                })
            }
        }

        private fun pages(connection: Connection, unit: UnitOfWork) {
            unit.failures.clear()
            for (i in 0 until unit.pageCount) {
                val page = unit.page(i)
                if (page.containsTransactionControl) ctx.sqlMayCommit = true
                when {
                    way == Way.HANDLER && appends(page) >= 0 -> handler.executePage(connection, page, unit.failures, timeoutMillis)
                    way == Way.HANDLER_WHEN_BEHIND && appends(page).let { it >= 0 && it < page.statementCount - 1 } ->
                        handler.executePage(connection, page, unit.failures, timeoutMillis)
                    way == Way.NOTICE -> noticed(connection, page, unit)
                    else -> today.executePage(connection, page, unit.failures, timeoutMillis)
                }
            }
            val failures = unit.failures
            if (failures.isNotEmpty()) throw if (failures.size == 1) failures[0] else AggregateFailureException(ArrayList(failures))
        }

        /** [BatchExecutor.executePage] with the statement kept until its warnings are read. */
        private fun noticed(connection: Connection, page: OperationPage, unit: UnitOfWork) {
            connection.prepareStatement(page.sql).use { statement ->
                net.jasperfx.weasel.CommandTimeouts.apply(statement, timeoutMillis)
                page.builder.bind(statement)
                val first = try {
                    statement.execute()
                } catch (e: SQLException) {
                    var warning = statement.warnings
                    val told = ArrayList<Long>()
                    while (warning != null) {
                        numbersIn(warning.message, told)
                        warning = warning.nextWarning
                    }
                    giveInOrder(page, told)
                    throw net.jasperfx.weasel.Translation.translate(page, e)
                }
                today.dispatch(statement, page, first, unit.failures)
            }
        }
    }

    companion object {
        /** The first statement of [page] that draws sequences, or -1. */
        internal fun appends(page: OperationPage): Int {
            for (k in page.operations.indices) {
                val op = page.operations[k]
                if (op is AppendEvents || op is InsertEvent) return page.firstStatementOf(k)
            }
            return -1
        }

        private fun streamsOf(unit: UnitOfWork): List<StreamAction> =
            unit.operations.mapNotNull { op ->
                when (op) {
                    is AppendEvents -> op.stream
                    is InsertEvent -> op.stream
                    is ToldAppend -> op.inner.stream
                    else -> null
                }
            }.distinct()

        /** The numbers the events of [unit] carry. */
        internal fun sequencesOf(unit: UnitOfWork): List<Long> = streamsOf(unit).flatMap { s -> s.events().map { it.sequence() } }.filter { it != 0L }

        /** An attempt starts with no number known: what an earlier attempt drew is that attempt's ([FailedAttempt]). */
        internal fun forget(unit: UnitOfWork) = streamsOf(unit).forEach { s -> s.events().forEach { it.sequence(0L) } }

        // ---- the ways that change what is sent ----

        /** The save's operations in one page, each append telling its numbers in a notice behind it. */
        private fun asNotices(unit: UnitOfWork, run: (UnitOfWork) -> Unit) {
            val told = UnitOfWork(unit.paging, unit.cache)
            var last = -1
            unit.operations.forEachIndexed { i, op -> if (op is AppendEvents) last = i }
            unit.operations.forEachIndexed { i, op ->
                told.add(if (op is AppendEvents) ToldAppend(op) else op)
                // with nothing behind the last append, no refusal can hide its answer
                if (i == last && i < unit.operations.size - 1) told.add(Tell)
            }
            told.build()
            run(told)
        }

        /** Two units, two round trips: the event operations up to the last append, and the rest. */
        private fun split(unit: UnitOfWork, run: (UnitOfWork, UnitOfWork) -> Unit) {
            val last = unit.operations.indexOfLast { it is AppendEvents || it is InsertEvent }
            val first = UnitOfWork(unit.paging, unit.cache)
            val second = UnitOfWork(unit.paging, unit.cache)
            unit.operations.forEachIndexed { i, op -> (if (i <= last) first else second).add(op) }
            first.build()
            second.build()
            run(first, second)
        }

        /** The numbers of one notice: `{version,seq,seq,…}` for each append, one behind the other. */
        internal fun numbersIn(notice: String?, into: MutableList<Long>) {
            if (notice == null || !notice.startsWith(MARK)) return
            for (answer in notice.substring(MARK.length).split('}')) {
                val numbers = answer.trimStart('{')
                if (numbers.isNotEmpty()) numbers.split(',').drop(1).mapTo(into) { it.toLong() }
            }
        }

        private fun giveInOrder(page: OperationPage, told: List<Long>) {
            var next = 0
            for (op in page.operations) if (op is ToldAppend) {
                for (event in op.inner.stream.events()) if (next < told.size) event.sequence(told[next++])
            }
        }

        internal const val MARK = "marten.drawn "
    }
}

/** An append whose answer is also added to a setting of the transaction, for [Tell] to say aloud. */
internal class ToldAppend(val inner: AppendEvents) : StorageOperation {
    override val returnsRows get() = true

    override fun configureCommand(builder: CommandBuilder) {
        // offset 0 keeps the planner from pulling the function up and calling it twice
        builder.append("select a.answer, set_config('marten.drawn', coalesce(current_setting('marten.drawn', true), '') || a.answer::text, true) from (")
        inner.configureCommand(builder)
        builder.append(" as answer offset 0) as a")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) = inner.postprocess(result, failures)
    override fun transform(e: PSQLException): Throwable? = inner.transform(e)
    override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = inner.couldHaveRaised(sem)
    override fun identifies(sem: ServerErrorMessage): Boolean = inner.identifies(sem)
}

/** Says the numbers of the appends ahead of it. An INFO message reaches the client whatever `client_min_messages` is. */
internal object Tell : StorageOperation {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("do \$\$ begin raise info 'marten.drawn %', current_setting('marten.drawn'); end \$\$")
    }

    override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {}
}

/**
 * Ways that ask the server after the failure, on the failed attempt's own connection, and cost a good save nothing.
 * A sequence's `currval` belongs to the server session and is not undone by a rollback.
 */
class AskAfterwards(schema: String) {
    private val sequence = DbObjectName(Identifier.of(schema), Identifier.of("mt_events_sequence"))
    private val events = DbObjectName(Identifier.of(schema), Identifier.of("mt_events"))

    /** The last number this server session drew, or null when it never drew one. */
    fun currval(connection: Connection): Long? = try {
        connection.prepareStatement("select currval(?::regclass)").use { ps ->
            ps.setString(1, sequence.toString())
            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    } catch (e: SQLException) {
        if (e.sqlState != "55000") throw e // not yet defined in this session
        connection.rollback()
        null
    }

    /**
     * The failed save's numbers by counting, or null when they cannot be told apart from another session's.
     *
     * [floor] is a number read from an answer before the save was sent, so everything the save drew is above it, and
     * nothing it drew is above [last], its own `currval`. A number in between that no committed row holds was drawn by
     * this save, or by another session that failed or has not committed. When there are exactly [drawn] such numbers,
     * they are all this save's. It needs [drawn] to be exact: the refusal must be known to be behind every append.
     */
    fun byCounting(connection: Connection, floor: Long, last: Long, drawn: Int): List<Long>? {
        if (last <= floor || last - floor > MAX_WINDOW) return null
        val sql = SqlText().append("select n from generate_series(?::bigint, ?::bigint) as n where not exists (select 1 from ")
            .appendIdentifier(events).append(" as e where e.seq_id = n) order by n limit ?")
        val free = ArrayList<Long>()
        connection.prepareStatement(sql.toString()).use { ps ->
            ps.setLong(1, floor + 1)
            ps.setLong(2, last)
            ps.setInt(3, drawn + 1)
            ps.executeQuery().use { rs -> while (rs.next()) free.add(rs.getLong(1)) }
        }
        return if (free.size == drawn) free else null
    }

    private companion object { const val MAX_WINDOW = 100_000L }
}
