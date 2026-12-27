package net.jasperfx.weasel

import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import javax.sql.DataSource

/** Paging limits (baseline §2.2, jvm_options §1(g)). */
data class PagingOptions(
    /** Marten's `UpdateBatchSize`. */
    val maxOperations: Int = 500,
    /** pgJDBC checks the WHOLE composite against 65,535; leave headroom like Weasel's 60,000. */
    val maxParameters: Int = 60_000,
    /** Request-size cap, so a huge composite cannot sit behind pgJDBC's deadlock heuristic (#194). */
    val maxRequestBytes: Long = 4L * 1024 * 1024,
    /**
     * Move row-returning statements after the others. OFF by default: Marten's operation order can be semantic
     * (stream locks first, #6083; FK order), so this is only safe when operations are independent.
     */
    val rowReturningLast: Boolean = false,
)

/**
 * One composite: a builder, the operations it holds, and which statement each operation ends at.
 *
 * The page also owns the result holder its statements are dispatched through (#18). It used to belong to the
 * [BatchExecutor], so two threads executing pages through one shared executor (the singleton command pipeline)
 * dispatched each other's result sets. A page belongs to one unit of work, and a unit of work to one caller, so the
 * holder is never shared; a reused unit of work reuses its pages, and with them the holder.
 */
class OperationPage internal constructor(@JvmField val builder: CommandBuilder) {
    internal val operations = ArrayList<StorageOperation>()
    internal var lastStatement = IntArray(16)
    internal val result = StatementResult()
    var sql: String = ""; internal set

    /**
     * True when the composite text contains COMMIT/END/PREPARE TRANSACTION. A page that can commit by itself is never
     * eligible for the "died before commit() was called" retry.
     */
    var containsTransactionControl = false; internal set
    val statementCount: Int get() = builder.statementCount
    val operationCount: Int get() = operations.size

    /** The operation at [k], in the order they were written. */
    fun operation(k: Int): StorageOperation = operations[k]

    /** The last statement operation [k] wrote. */
    fun lastStatementOf(k: Int): Int = lastStatement[k]

    internal fun add(op: StorageOperation) {
        if (operations.size == lastStatement.size) lastStatement = lastStatement.copyOf(lastStatement.size * 2)
        lastStatement[operations.size] = builder.statementCount - 1
        operations.add(op)
    }

    /** The operation that wrote statement [s]. */
    fun ownerOf(s: Int): Int {
        for (k in operations.indices) if (lastStatement[k] >= s) return k
        return -1
    }

    fun firstStatementOf(k: Int): Int = if (k == 0) 0 else lastStatement[k - 1] + 1

    internal fun reset() { builder.reset(); operations.clear(); sql = "" }
}

/**
 * A unit of work: operations built into pages ONCE (Marten's `UpdateBatch.BuildPages` + `OperationPage` ctor), then
 * executed as many times as the retry policy allows. Owns its pooled rentals and releases them once (#5262).
 * Reusable across saveChanges calls through [reset], so a session allocates its pages and builders once.
 */
class UnitOfWork(val paging: PagingOptions = PagingOptions(), val cache: CompositeCache? = null) {
    val rentals = ArrayRentals()
    private val pagePool = ArrayList<OperationPage>()
    private var pageCountField = 0
    private val ops = ArrayList<StorageOperation>()
    private var built = false

    /** Reused per attempt, cleared at the start of each one (#5585). A thrown aggregate copies it. */
    /** Failures collected across pages by [BatchExecutor.executePage]; public because marten's pipeline drives pages itself. */
    val failures = ArrayList<Throwable>(4)

    /**
     * Told each time the retry rules replace an attempt that had begun to send its pages, with that attempt's failure,
     * before the next one starts (#54). The attempt was rolled back; what the operations learned from its answers is
     * still where they put it. Null for nobody. [reset] leaves it alone.
     */
    @JvmField var onAttemptReplaced: java.util.function.Consumer<Throwable>? = null

    /** Allocates a view; use [pageCount] and [page] on hot paths. */
    val pages: List<OperationPage> get() = pagePool.subList(0, pageCount)
    val pageCount: Int get() = pageCountField
    fun page(i: Int): OperationPage = pagePool[i]

    fun add(op: StorageOperation): UnitOfWork { check(!built) { "already built" }; ops.add(op); return this }
    val operations: List<StorageOperation> get() = ops

    /** True when nothing was added since the last [reset]. */
    val isEmpty: Boolean get() = ops.isEmpty()

    /**
     * Take the operations that match [predicate] out again, before the unit of work is built: a session's eject.
     * Returns how many were removed. What a removed operation rented stays rented until [reset].
     */
    fun removeIf(predicate: java.util.function.Predicate<StorageOperation>): Int {
        check(!built) { "already built" }
        var removed = 0
        var i = 0
        while (i < ops.size) {
            if (predicate.test(ops[i])) { ops.removeAt(i); removed++ } else i++
        }
        return removed
    }

    /**
     * Put the operations in the order of [comparator], before the unit of work is built. The sort is stable:
     * operations the comparator calls equal keep the order they were added in.
     */
    fun sortWith(comparator: Comparator<StorageOperation>) {
        check(!built) { "already built" }
        ops.sortWith(comparator)
    }

    /**
     * Back to before [build], keeping the operations and what they rented: a session whose commit failed keeps its
     * pending work, and may add to it, eject from it and try again. An operation's [StorageOperation.configureCommand]
     * then runs again, which it must allow (see there).
     */
    fun rewind() {
        for (i in 0 until pageCountField) pagePool[i].reset()
        pageCountField = 0
        failures.clear()
        built = false
    }

    fun build() {
        if (built) return
        built = true
        if (ops.isEmpty()) return
        if (paging.rowReturningLast) {
            for (op in ops) if (!op.returnsRows) place(op)
            for (op in ops) if (op.returnsRows) place(op)
        } else {
            for (i in ops.indices) place(ops[i])
        }
        for (i in 0 until pageCountField) {
            val p = pagePool[i]
            val composite = p.builder.composeEntry(cache)
            p.sql = composite.sql
            p.containsTransactionControl = composite.containsTransactionControl
        }
    }

    private fun current(): OperationPage {
        if (pageCountField == 0) newPage()
        return pagePool[pageCountField - 1]
    }

    private fun newPage(): OperationPage {
        if (pageCountField == pagePool.size) pagePool.add(OperationPage(CommandBuilder()))
        val p = pagePool[pageCountField++]
        p.reset()
        return p
    }

    private fun place(op: StorageOperation) {
        var page = current()
        if (page.operationCount >= paging.maxOperations) page = newPage()
        page.builder.mark()
        page.builder.startNewCommand()
        op.configureCommand(page.builder)
        if (page.operationCount > 0 && overflows(page.builder)) {
            page.builder.rewindToMark()
            page = newPage()
            page.builder.startNewCommand()
            op.configureCommand(page.builder)
        }
        val own = page.builder.totalParameterCount - page.builder.markedParameterCount
        if (own > CommandBuilder.MAX_PARAMETERS)
            throw IllegalStateException("one operation binds $own parameters, over pgJDBC's 65,535")
        page.add(op)
    }

    private fun overflows(b: CommandBuilder) =
        b.totalParameterCount > paging.maxParameters || b.estimatedBytes + b.sqlLength > paging.maxRequestBytes

    /** Release rentals exactly once, after the unit of work (success or failure), and make the object reusable. */
    fun reset() {
        rentals.releaseAll()
        for (i in 0 until pageCountField) pagePool[i].reset()
        pageCountField = 0
        ops.clear()
        failures.clear()
        built = false
    }
}

/** Marten's `ITransactionParticipant`: before-commit may run once per attempt; after-commit once, after COMMIT (#5603). */
interface TransactionParticipant {
    fun beforeCommit(connection: Connection) {}
    fun afterCommit() {}
}

/**
 * Executes units of work through a [TransactionStrategy] (#10). With the default [OwnedTransactions] (Marten's
 * `AutoClosingLifetime`) each attempt takes a NEW connection from the pool and a NEW transaction, re-sends the SAME
 * built pages with a NEW failure list, and returns the connection. Under a strategy that does not own its transaction
 * (joined, [CallerOwnedTransaction]) there is exactly one attempt and the library never commits or rolls back.
 *
 * [execute] and [executeOn] are not thread-safe: one executor per session (they reuse the executor's attempt context
 * and work object, so an execution allocates nothing of its own). [executePage] IS thread-safe: it keeps no state of
 * its own (the result holder is the page's), so one executor may serve concurrent callers of [executePage], as the
 * singleton command pipeline's does (#18), as long as no page is executed by two threads at once.
 */
class BatchExecutor(
    private val strategy: TransactionStrategy,
    @JvmField var policy: RetryPolicy,
) {
    /** Owned transactions on [dataSource] at READ COMMITTED, with the default retry policy. */
    constructor(dataSource: DataSource) : this(OwnedTransactions(dataSource), RetryPolicy())
    constructor(dataSource: DataSource, policy: RetryPolicy) : this(OwnedTransactions(dataSource), policy)
    constructor(dataSource: DataSource, policy: RetryPolicy, isolation: Int) : this(OwnedTransactions(dataSource, isolation), policy)
    constructor(strategy: TransactionStrategy) : this(strategy, RetryPolicy())

    private val ctx = AttemptContext()

    /** Where this executor's transactions come from. */
    val transactionStrategy: TransactionStrategy get() = strategy

    /** Told about every execution (#10). [StoreObserver.NONE] by default. */
    @JvmField var observer: StoreObserver = StoreObserver.NONE

    /**
     * The limit on one round trip, in milliseconds; 0 for none. Enforced by the driver ([CommandTimeouts]): the
     * statement is cancelled and fails with SQLSTATE 57014, which is never retried.
     */
    @JvmField var commandTimeoutMillis: Long = 0

    /** Where each composite's SQL is written at debug level, without its bound values; null for nowhere. */
    @JvmField var sqlLogger: System.Logger? = null

    /** Keeps the answers ahead of a refused statement, for the pages it wants (#54); null for no page. */
    @JvmField var answerKeeper: AnswerKeeper? = null

    /** For tests: how many attempts the last [execute] made, and how it classified the last failure. */
    val lastAttempts: Int get() = ctx.attempts
    val lastOutcome: Outcome? get() = ctx.lastOutcome

    /** Benchmark hook: roll back instead of committing. Only for the default [OwnedTransactions]. */
    var rollbackInsteadOfCommit: Boolean
        get() = (strategy as? OwnedTransactions)?.rollbackInsteadOfCommit ?: false
        set(value) {
            val owned = strategy as? OwnedTransactions ?: throw UnsupportedOperationException("only OwnedTransactions can roll back instead of committing")
            owned.rollbackInsteadOfCommit = value
        }

    // The attempt's work, allocated once: it reads the unit of work from these fields, so an attempt allocates nothing.
    private var currentUow: UnitOfWork? = null
    private var currentParticipants: List<TransactionParticipant> = emptyList()
    private val attemptWork = ConnectionWork<Any?> { conn -> runPages(conn); null }

    fun execute(uow: UnitOfWork) = run(uow, emptyList(), strategy)

    fun execute(uow: UnitOfWork, participants: List<TransactionParticipant>) = run(uow, participants, strategy)

    /**
     * Caller-owned transaction (Marten's `ExternalTransaction` / a caller-supplied connection): ONE attempt, never
     * rolled back by the library (statement 20). The first failure is recorded so a later 25P02 reports it (#5583).
     */
    fun executeOn(tx: CallerOwnedTransaction, uow: UnitOfWork) = run(uow, emptyList(), tx)

    private fun run(uow: UnitOfWork, participants: List<TransactionParticipant>, tx: TransactionStrategy) {
        uow.build()
        if (uow.pageCount == 0) return
        // #5528: RepeatableRead and above are attempted once.
        val p = if (tx is OwnedTransactions && tx.isolation >= Connection.TRANSACTION_REPEATABLE_READ) RetryPolicy.Once else policy
        val owns = tx.ownsTransaction()
        val obs = observer
        ctx.reset(ownsTransaction = owns)
        ctx.observer = obs
        ctx.kind = CommandKind.UnitOfWork
        val started = if (obs === StoreObserver.NONE) 0L else System.nanoTime()
        obs.commandStarted(CommandKind.UnitOfWork)
        currentUow = uow
        currentParticipants = participants
        var replaced: Exception? = null
        try {
            p.runWrite(ctx) { attempt ->
                if (attempt > 1 && ctx.sentWrites) uow.onAttemptReplaced?.accept(replaced!!)
                ctx.sentWrites = false
                try {
                    tx.inTransaction(ctx, attempt, attemptWork)
                } catch (e: Exception) {
                    replaced = e
                    throw e
                }
            }
        } catch (e: Throwable) {
            obs.commandFailed(CommandKind.UnitOfWork, ctx.attempts, ctx.lastOutcome ?: Outcome.Unknown, e)
            throw e
        } finally {
            currentUow = null
            currentParticipants = emptyList()
        }
        if (owns) {
            // Returning from an owning strategy means committed.
            for (i in participants.indices) participants[i].afterCommit()
            if (obs !== StoreObserver.NONE) obs.committed(CommandKind.UnitOfWork, ctx.attempts, System.nanoTime() - started)
        } else {
            for (i in participants.indices) { val pt = participants[i]; tx.afterCommit(ctx) { pt.afterCommit() } }
            if (obs !== StoreObserver.NONE) {
                val attempts = ctx.attempts
                tx.afterCommit(ctx) { obs.committed(CommandKind.UnitOfWork, attempts, System.nanoTime() - started) }
                obs.commandHandedOver(CommandKind.UnitOfWork, attempts, System.nanoTime() - started)
            }
        }
    }

    /** One attempt's writes, on the strategy's connection; then the participants' before-commit. */
    private fun runPages(conn: Connection) {
        val uow = currentUow!!
        val failures = uow.failures
        failures.clear()
        // a strategy that joined someone's transaction marks it rollback-only when the work fails from here on
        ctx.sentWrites = true
        for (i in 0 until uow.pageCount) {
            val page = uow.page(i)
            if (page.containsTransactionControl) ctx.sqlMayCommit = true
            executePage(conn, page, failures)
        }
        if (failures.isNotEmpty()) throw if (failures.size == 1) failures[0] else AggregateFailureException(ArrayList(failures))
        ctx.observer.flushed(CommandKind.UnitOfWork, uow.pageCount, uow.operations.size)
        val participants = currentParticipants
        for (i in participants.indices) participants[i].beforeCommit(conn)
    }

    /**
     * Executes one page on [conn] (no retry, no transaction handling); marten's handler pipeline drives this.
     * Thread-safe (#18): it touches only its arguments.
     */
    fun executePage(conn: Connection, page: OperationPage, failures: MutableList<Throwable>) =
        executePage(conn, page, failures, commandTimeoutMillis)

    /** [executePage] with a limit of its own, for a caller that shares this executor (the command pipeline). */
    fun executePage(conn: Connection, page: OperationPage, failures: MutableList<Throwable>, commandTimeoutMillis: Long) =
        executePage(conn, page, failures, commandTimeoutMillis, observer)

    /** [executePage] reporting the composite's SQL to [observer], for a caller whose observer is not this executor's. */
    fun executePage(conn: Connection, page: OperationPage, failures: MutableList<Throwable>, commandTimeoutMillis: Long, observer: StoreObserver) {
        observer.executing(page.sql)
        val log = sqlLogger
        if (log != null && log.isLoggable(System.Logger.Level.DEBUG)) log.log(System.Logger.Level.DEBUG, page.sql)
        val keeper = answerKeeper
        if (keeper != null && keeper.wants(page) && keeper.execute(conn, page, failures, commandTimeoutMillis)) return
        conn.prepareStatement(page.sql).use { ps ->
            CommandTimeouts.apply(ps, commandTimeoutMillis)
            page.builder.bind(ps)
            val first = try {
                ps.execute()
            } catch (e: SQLException) {
                throw Translation.translate(page, e)
            }
            dispatch(ps, page, first, failures)
        }
    }

    /** Walk results strictly in statement order, one callback per statement, each with its OWN count. */
    internal fun dispatch(ps: PreparedStatement, page: OperationPage, firstIsResultSet: Boolean, failures: MutableList<Throwable>) {
        var isRs = firstIsResultSet
        val r = page.result
        val ops = page.operations
        var k = 0
        for (s in 0 until page.statementCount) {
            while (page.lastStatement[k] < s) k++
            val op = ops[k]
            if (isRs) {
                r.resultSet = ps.resultSet; r.updateCount = -1
            } else {
                val c = ps.largeUpdateCount
                if (c == -1L) throw CommandException("statement $s of ${page.statementCount} returned no result", null, page.sql, s)
                r.resultSet = null; r.updateCount = c
            }
            r.statementIndex = s
            r.localIndex = s - page.firstStatementOf(k)
            try {
                op.postprocess(r, failures)
            } catch (e: SQLException) {
                throw Translation.wrap(page, e, s)
            } finally {
                r.resultSet = null
            }
            isRs = ps.moreResults
        }
        if (isRs || ps.largeUpdateCount != -1L)
            throw CommandException("more results than the ${page.statementCount} statements written", null, page.sql)
    }

}

internal object TransactionControl {
    private val WORDS = arrayOf("commit", "end", "prepare", "rollback")

    /**
     * Conservative: any of the words at a word boundary (parameters are never in the text). One pass, checking a word
     * only where its first letter appears. Runs once per shape when a CompositeCache is used.
     */
    fun scan(sql: String): Boolean {
        val n = sql.length
        var i = 0
        while (i < n) {
            val c = sql[i].code or 0x20 // ASCII lower-case
            if (c == 'c'.code || c == 'e'.code || c == 'p'.code || c == 'r'.code) {
                val before = if (i == 0) ' ' else sql[i - 1]
                if (!before.isLetterOrDigit() && before != '_') {
                    for (w in WORDS) {
                        if (w[0].code == c && sql.regionMatches(i, w, 0, w.length, ignoreCase = true)) {
                            val after = if (i + w.length >= n) ' ' else sql[i + w.length]
                            if (!after.isLetterOrDigit() && after != '_') return true
                        }
                    }
                }
            }
            i++
        }
        return false
    }
}

/** Exception translation, inside the retried block (statement 21). */
object Translation {
    /** Attribute a failure from `execute()` to an operation, offer it to that operation only, then built-ins. */
    fun translate(page: OperationPage, e: SQLException): Throwable {
        val idx = Attribution.statementIndexOf(page, e)
        if (e is PSQLException && idx >= 0) {
            val op = page.operations[page.ownerOf(idx)]
            op.transform(e)?.let { return it }
        } else if (e is PSQLException) {
            // several operations could have raised it and the error names none: what any of them would say (#42)
            Attribution.sharedTransform(page, e)?.let { return it }
        }
        return builtIns(page, e, idx)
    }

    fun wrap(page: OperationPage, e: SQLException, statementIndex: Int): Throwable = builtIns(page, e, statementIndex)

    private fun builtIns(page: OperationPage, e: SQLException, idx: Int): Throwable {
        if (e.sqlState == SqlStates.SERIALIZATION_FAILURE) return ConcurrentUpdateException("40001 serialization failure", e)
        return CommandException(e.message ?: "command failed", e, page.sql, idx)
    }
}

/**
 * Q2, public-API attribution: pgJDBC drops the results of the statements before the failure and does not say which
 * sub-statement failed, so the only evidence is the ServerErrorMessage (table, constraint, routine, where). Unique
 * match = attributed; zero or several = -1 (unattributed, and offered to nobody, as Marten does once attribution fails).
 */
object Attribution {
    fun statementIndexOf(page: OperationPage, e: SQLException, useValues: Boolean = true): Int {
        val sem = (e as? PSQLException)?.serverErrorMessage ?: return -1
        val byTable = unique(page, sem) { op -> op.couldHaveRaised(sem) }
        if (byTable != AMBIGUOUS || !useValues) return if (byTable < 0) -1 else page.firstStatementOf(byTable)
        val byValue = unique(page, sem) { op -> op.identifies(sem) }
        return if (byValue < 0) -1 else page.firstStatementOf(byValue)
    }

    /**
     * What the operations of [page] that could have raised [e] say of it together, when the error singles none of
     * them out: the first answer of [StorageOperation.transformShared], in the order the operations were queued.
     */
    fun sharedTransform(page: OperationPage, e: PSQLException): Throwable? {
        val sem = e.serverErrorMessage ?: return null
        val ops = page.operations
        for (k in ops.indices) {
            if (ops[k].couldHaveRaised(sem)) ops[k].transformShared(e)?.let { return it }
        }
        return null
    }

    private const val NONE = -1
    private const val AMBIGUOUS = -2

    private inline fun unique(page: OperationPage, sem: org.postgresql.util.ServerErrorMessage, test: (StorageOperation) -> Boolean): Int {
        var found = NONE
        val ops = page.operations
        for (k in ops.indices) {
            if (test(ops[k])) {
                if (found >= 0) return AMBIGUOUS
                found = k
            }
        }
        return found
    }
}
