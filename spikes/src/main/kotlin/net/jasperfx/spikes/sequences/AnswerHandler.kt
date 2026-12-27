package net.jasperfx.spikes.sequences

import net.jasperfx.marten.events.AppendEvents
import net.jasperfx.marten.events.InsertEvent
import net.jasperfx.weasel.BatchExecutor
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.OperationPage
import net.jasperfx.weasel.PooledArray
import net.jasperfx.weasel.PooledLongArray
import net.jasperfx.weasel.PooledStringArray
import net.jasperfx.weasel.PooledUuidArray
import net.jasperfx.weasel.Translation
import org.postgresql.core.BaseConnection
import org.postgresql.core.BaseStatement
import org.postgresql.core.CachedQuery
import org.postgresql.core.Field
import org.postgresql.core.Oid
import org.postgresql.core.ParameterList
import org.postgresql.core.Query
import org.postgresql.core.QueryExecutor
import org.postgresql.core.ResultCursor
import org.postgresql.core.ResultHandlerBase
import org.postgresql.core.Tuple
import org.postgresql.jdbc.PgConnection
import org.postgresql.jdbc.PreferQueryMode
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.SQLWarning
import java.sql.Types
import java.util.TimerTask
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * An EXPERIMENT (#54), never the library's path: a page sent through pgJDBC's `QueryExecutor` with a result handler
 * of our own, so that the answers of the statements ahead of a refused one are kept. `PreparedStatement.execute()`
 * receives the same answers and drops them when the round trip fails.
 *
 * What it had to build again, because pgJDBC keeps it in `PgStatement`: the query timer and its race with the end of
 * the statement ([QueryTimer]), the count that decides when a statement becomes a named one, the execution flags,
 * the binding of parameters ([ParameterListBinder]), result sets and the walk over the answers.
 */
class AnswerHandlerExecutor(
    /** Today's path, for a connection that does not unwrap and a value the binder does not know. */
    private val fallback: BatchExecutor,
) {
    val handled = AtomicInteger()
    val fellBack = AtomicInteger()

    /**
     * Run [page] on [connection]. When the server refuses a statement, the append operations it had answered before
     * that are given their answers ([knownBeforeTheFailure]), and then the error is raised, translated as today.
     */
    fun executePage(connection: Connection, page: OperationPage, failures: MutableList<Throwable>, timeoutMillis: Long) {
        val pg = unwrap(connection)
        if (pg == null || !ParameterListBinder.knows(page)) {
            fellBack.incrementAndGet()
            fallback.executePage(connection, page, failures, timeoutMillis)
            return
        }
        handled.incrementAndGet()
        val executor = pg.queryExecutor
        val cached = executor.borrowQuery(page.sql)
        try {
            val parameters = cached.query.createParameterList()
            page.builder.bind(ParameterListBinder(parameters))
            val answers = Answers(page.statementCount)
            // Only creates result sets over rows already received: nothing is sent through it. Opened before the page is
            // sent, because a connection the server ended opens no statement, and its answers would be lost with it
            (pg.createStatement() as BaseStatement).use { carrier ->
                val refused = send(pg, executor, cached, parameters, answers, timeoutMillis)
                if (refused != null) {
                    knownBeforeTheFailure(page, answers, carrier)
                    throw Translation.translate(page, refused)
                }
                dispatch(page, answers, carrier, failures)
            }
        } finally {
            executor.releaseQuery(cached)
        }
    }

    private fun send(pg: PgConnection, executor: QueryExecutor, cached: CachedQuery, parameters: ParameterList, answers: Answers, timeoutMillis: Long): SQLException? {
        // PgStatement.isOneShotQuery: the driver names a statement on the server once it has run prepareThreshold times
        cached.increaseExecuteCount()
        val threshold = pg.prepareThreshold
        var flags = 0
        if (threshold == 0 || cached.executeCount < threshold) flags = flags or QueryExecutor.QUERY_ONESHOT
        if (pg.autoCommit) flags = flags or QueryExecutor.QUERY_SUPPRESS_BEGIN
        if (pg.hintReadOnly()) flags = flags or QueryExecutor.QUERY_READ_ONLY_HINT
        if (pg.preferQueryMode == PreferQueryMode.SIMPLE) flags = flags or QueryExecutor.QUERY_EXECUTE_AS_SIMPLE
        val timer = if (timeoutMillis > 0) QueryTimer(pg).also { pg.addTimerTask(it, timeoutMillis) } else null
        return try {
            executor.execute(cached.query, parameters, answers, 0, 0, flags)
            null
        } catch (e: SQLException) {
            e
        } finally {
            timer?.finish()
        }
    }

    private fun dispatch(page: OperationPage, answers: Answers, carrier: BaseStatement, failures: MutableList<Throwable>) {
        if (answers.count != page.statementCount) {
            throw CommandException("${answers.count} answers for the ${page.statementCount} statements written", null, page.sql)
        }
        var k = 0
        for (s in 0 until answers.count) {
            while (page.lastStatement[k] < s) k++
            answer(page, answers, carrier, k, s, failures)
        }
    }

    /** The answers of the appends that ran before the refusal: their events learn the sequences they drew. */
    private fun knownBeforeTheFailure(page: OperationPage, answers: Answers, carrier: BaseStatement) {
        val ignored = ArrayList<Throwable>(0)
        var k = 0
        for (s in 0 until answers.count) {
            while (page.lastStatement[k] < s) k++
            val op = page.operations[k]
            if (op is AppendEvents || op is InsertEvent) answer(page, answers, carrier, k, s, ignored)
        }
    }

    private fun answer(page: OperationPage, answers: Answers, carrier: BaseStatement, k: Int, s: Int, failures: MutableList<Throwable>) {
        val r = page.result
        val rows = answers.rows[s]
        if (rows != null) {
            r.resultSet = carrier.createResultSet(answers.queries[s]!!, answers.fields[s]!!, rows, null)
            r.updateCount = -1
        } else {
            r.resultSet = null
            r.updateCount = answers.updateCounts[s]
        }
        r.statementIndex = s
        r.localIndex = s - page.firstStatementOf(k)
        try {
            page.operations[k].postprocess(r, failures)
        } catch (e: SQLException) {
            throw Translation.wrap(page, e, s)
        } finally {
            r.resultSet = null
        }
    }

    companion object {
        /** The driver's connection under [connection], or null: a wrapper is free not to give it. */
        fun unwrap(connection: Connection): PgConnection? {
            if (connection is PgConnection) return connection
            return try {
                if (connection.isWrapperFor(PgConnection::class.java)) connection.unwrap(PgConnection::class.java) else null
            } catch (_: SQLException) {
                null
            }
        }
    }
}

/** The answers of one round trip, in the order the server gave them. */
private class Answers(statements: Int) : ResultHandlerBase() {
    var count = 0
    val queries = arrayOfNulls<Query>(statements)
    val fields = arrayOfNulls<Array<Field>>(statements)
    val rows = arrayOfNulls<MutableList<Tuple>>(statements)
    val updateCounts = LongArray(statements)

    override fun handleResultRows(fromQuery: Query, fields: Array<Field>, tuples: MutableList<Tuple>, cursor: ResultCursor?) {
        val at = count++
        if (at >= queries.size) return
        queries[at] = fromQuery
        this.fields[at] = fields
        rows[at] = tuples
    }

    override fun handleCommandStatus(status: String, updateCount: Long, insertOID: Long) {
        val at = count++
        if (at < updateCounts.size) updateCounts[at] = updateCount
    }

    override fun handleWarning(warning: SQLWarning) {}
}

/**
 * `PgStatement`'s query timer: cancels the running statement on a second socket, and makes [finish] wait for a cancel
 * already on its way, so that it cannot hit the connection's next statement.
 */
private class QueryTimer(private val connection: BaseConnection) : TimerTask() {
    private val state = AtomicInteger(IN_QUERY)
    private val monitor = Object()

    override fun run() {
        if (!state.compareAndSet(IN_QUERY, CANCELING)) return
        try {
            connection.cancelQuery()
        } catch (_: SQLException) {
            // nothing more can be done: the statement runs on, as with the driver's own timer
        } finally {
            synchronized(monitor) {
                state.set(IDLE)
                monitor.notifyAll()
            }
        }
    }

    fun finish() {
        cancel()
        connection.purgeTimerTasks()
        if (state.compareAndSet(IN_QUERY, IDLE)) return
        var interrupted = false
        synchronized(monitor) {
            while (state.get() != IDLE) {
                try {
                    monitor.wait()
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private companion object {
        const val IN_QUERY = 0
        const val CANCELING = 1
        const val IDLE = 2
    }
}

/**
 * The seven setters `CommandBuilder.bind` calls, writing what pgJDBC's own `PgPreparedStatement` writes: the same OID
 * and the same bytes for each. The rest of `PreparedStatement` throws.
 */
internal class ParameterListBinder(private val to: ParameterList) : PreparedStatement by UNSUPPORTED {
    override fun setLong(parameterIndex: Int, x: Long) = to.setBinaryParameter(parameterIndex, ByteArray(8).also { PooledArray.putLong(it, 0, x) }, Oid.INT8)
    override fun setInt(parameterIndex: Int, x: Int) = to.setBinaryParameter(parameterIndex, ByteArray(4).also { PooledArray.putInt(it, 0, x) }, Oid.INT4)
    override fun setBoolean(parameterIndex: Int, x: Boolean) = to.setLiteralParameter(parameterIndex, if (x) "TRUE" else "FALSE", Oid.BOOL)
    override fun setString(parameterIndex: Int, x: String?) = to.setStringParameter(parameterIndex, x!!, Oid.VARCHAR)

    override fun setNull(parameterIndex: Int, sqlType: Int) = to.setNull(
        parameterIndex,
        when (sqlType) {
            Types.BIGINT -> Oid.INT8
            Types.INTEGER -> Oid.INT4
            Types.VARCHAR -> Oid.VARCHAR
            else -> Oid.UNSPECIFIED
        },
    )

    override fun setObject(parameterIndex: Int, x: Any?) {
        when (x) {
            is UUID -> {
                val bytes = ByteArray(16)
                PooledArray.putLong(bytes, 0, x.mostSignificantBits)
                PooledArray.putLong(bytes, 8, x.leastSignificantBits)
                to.setBinaryParameter(parameterIndex, bytes, Oid.UUID)
            }
            is PooledArray -> array(parameterIndex, x)
            is LongArray -> array(parameterIndex, PooledLongArray(x.size).also { a -> a.count = x.size; for (i in x.indices) a[i] = x[i] })
            is Array<*> -> {
                // the driver sends a String[] as varchar[], where a pooled array is text[]
                val bytes = bytesOf(PooledStringArray(x.size).also { a -> a.count = x.size; for (i in x.indices) a[i] = x[i] as String? })
                PooledArray.putInt(bytes, ELEMENT_OID_AT, Oid.VARCHAR)
                to.setBinaryParameter(parameterIndex, bytes, Oid.VARCHAR_ARRAY)
            }
            else -> throw UnsupportedOperationException()
        }
    }

    private fun array(parameterIndex: Int, array: PooledArray) {
        val bytes = bytesOf(array)
        val oid = when (array) {
            is PooledLongArray -> Oid.INT8_ARRAY
            is PooledUuidArray -> Oid.UUID_ARRAY
            else -> Oid.TEXT_ARRAY
        }
        to.setBinaryParameter(parameterIndex, bytes, oid)
    }

    private fun bytesOf(array: PooledArray) = ByteArray(array.lengthInBytes()).also { array.toBytes(it, 0) }

    companion object {
        /** Where the binary form of an array has its elements' type: behind the dimensions and the flags. */
        private const val ELEMENT_OID_AT = 8

        /** False when the page binds a value only `PgPreparedStatement` can encode (a date, a time, a decimal, …). */
        fun knows(page: OperationPage): Boolean {
            for (i in 0 until page.builder.totalParameterCount) {
                when (val value = page.builder.parameterValue(i)) {
                    null, is Long, is Int, is Boolean, is String, is UUID, is PooledArray, is LongArray -> {}
                    is Array<*> -> if (!value.isArrayOf<String>()) return false
                    else -> return false
                }
            }
            return true
        }

        private val UNSUPPORTED: PreparedStatement = Proxy.newProxyInstance(
            ParameterListBinder::class.java.classLoader, arrayOf(PreparedStatement::class.java),
            InvocationHandler { _, method, _ -> throw UnsupportedOperationException(method.name) },
        ) as PreparedStatement
    }
}
