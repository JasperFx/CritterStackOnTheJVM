package net.jasperfx.weasel

import org.postgresql.core.BaseConnection
import org.postgresql.core.BaseStatement
import org.postgresql.core.CachedQuery
import org.postgresql.core.Field
import org.postgresql.core.ParameterList
import org.postgresql.core.Query
import org.postgresql.core.QueryExecutor
import org.postgresql.core.ResultCursor
import org.postgresql.core.ResultHandler
import org.postgresql.core.ResultHandlerBase
import org.postgresql.core.Tuple
import org.postgresql.jdbc.PgConnection
import org.postgresql.jdbc.PgStatement
import org.postgresql.jdbc.PreferQueryMode
import java.lang.reflect.Modifier
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLWarning
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps the answers a refused round trip had already been given (#54). `PreparedStatement.execute()` receives the
 * answer of every statement ahead of the refused one and drops them when the round trip fails; a save then never
 * learns the sequence numbers its events drew. A page this keeper [wants] is sent through pgJDBC's `QueryExecutor`
 * instead, with a result handler of our own, and when the server refuses it the operations the keeper [keeps] are
 * given the answers they had before the failure is raised.
 *
 * **Not an API.** It is public because `marten` is another module, it stands on classes pgJDBC calls internal, and it
 * goes away when the driver hands the answers over itself.
 *
 * Everything else about the page is what [BatchExecutor.executePage] does without it: the same messages, limit, count of
 * executions before a statement is named, callbacks, counts and exceptions. What cannot be rebuilt the same way takes
 * the ordinary path, always before anything was sent:
 *
 * - a connection that does not unwrap to pgJDBC's (the class of the wrapper is remembered);
 * - a driver without the methods this needs, or any other [LinkageError] while the page is prepared (remembered, and
 *   the store never tries again);
 * - a connection set to force binary transfer, and a value `DriverParameters` does not know. Those cost that page only.
 *
 * A [LinkageError] after the page was sent is thrown as it is. No retry rule re-runs an `Error`, so the save cannot run
 * twice; the keeper remembers it ([unlinkedBy]) and later pages take the ordinary path.
 *
 * One per store, shared by its sessions: it is thread-safe.
 */
abstract class AnswerKeeper {
    /** Whether a refusal of [page] could lose an answer worth keeping. Asked for every page, so it must be cheap. */
    abstract fun wants(page: OperationPage): Boolean

    /** Whether [operation] is to be given its answer when a later statement of the page is refused. */
    abstract fun keeps(operation: StorageOperation): Boolean

    /** The wrapper class that last said it holds no connection of pgJDBC's. */
    @Volatile private var opaque: Class<*>? = null

    @Volatile private var driverChecked = false

    /** Why this keeper gave up on the driver, or null. */
    @Volatile
    var unlinkedBy: LinkageError? = null
        private set

    /** How many pages went through the keeper's handler. For tests. */
    private val handledPages = AtomicInteger()
    val handled: Int get() = handledPages.get()

    /** Test hook: called while a page is prepared (false) and once it was sent and answered (true). */
    internal var probe: ((sent: Boolean) -> Unit)? = null

    /** Run [page] on [connection]; false when nothing was sent and the page is to take the ordinary path. */
    internal fun execute(connection: Connection, page: OperationPage, failures: MutableList<Throwable>, timeoutMillis: Long): Boolean {
        if (unlinkedBy != null) return false
        val trip = try {
            if (!driverChecked) {
                DriverShape.check()
                driverChecked = true
            }
            probe?.invoke(false)
            val pg = unwrap(connection) ?: return false
            prepare(pg, page, timeoutMillis) ?: return false
        } catch (e: LinkageError) {
            unlinkedBy = e
            return false
        }
        handledPages.incrementAndGet()
        try {
            val refused = linked { trip.send().also { probe?.invoke(true) } }
            if (refused != null) {
                trip.giveKnown()
                throw Translation.translate(page, refused)
            }
            trip.dispatch(failures)
        } finally {
            linked { trip.close() }
        }
        return true
    }

    /** Remembers a [LinkageError] of the driver's, and lets it go on. The callbacks of operations are not run in here. */
    internal inline fun <T> linked(work: () -> T): T = try {
        work()
    } catch (e: LinkageError) {
        unlinkedBy = e
        throw e
    }

    private fun unwrap(connection: Connection): PgConnection? {
        if (connection is PgConnection) return connection
        if (connection.javaClass === opaque) return null
        return try {
            if (!connection.isWrapperFor(PgConnection::class.java)) {
                opaque = connection.javaClass
                return null
            }
            val pg = connection.unwrap(PgConnection::class.java)
            // Sends nothing. HikariCP rolls back what a returned connection left open only when the connection was used
            // through its wrapper, and this is the one use of the wrapper it counts that has no effect of its own
            connection.metaData
            pg
        } catch (_: SQLException) {
            // a closed connection, say: the ordinary path reports it, and nothing is remembered
            null
        }
    }

    /** Null when this connection, or a value of the page, is one the handler does not rebuild. Nothing is sent. */
    private fun prepare(pg: PgConnection, page: OperationPage, timeoutMillis: Long): RoundTrip? {
        if (pg.forceBinary || pg.prepareThreshold < 0) return null
        val carrier = pg.createStatement() as? PgStatement ?: return null
        var cached: CachedQuery? = null
        var trip: RoundTrip? = null
        try {
            cached = pg.queryExecutor.borrowQuery(page.sql)
            val parameters = cached.query.createParameterList()
            if (page.builder.bindTo(DriverParameters(pg, parameters))) {
                // the caller's limit, or what the connection gives every statement of its own
                val limit = if (timeoutMillis > 0) timeoutMillis else carrier.queryTimeoutMs
                trip = RoundTrip(this, pg, page, carrier, cached, parameters, limit)
            }
            return trip
        } finally {
            if (trip == null) {
                if (cached != null) pg.queryExecutor.releaseQuery(cached)
                carrier.close()
            }
        }
    }
}

/** One page on its way: everything pgJDBC's `PgStatement` and `PgPreparedStatement` keep for one execution. */
private class RoundTrip(
    private val keeper: AnswerKeeper,
    private val pg: PgConnection,
    private val page: OperationPage,
    /** Opened before the page is sent: a connection the server ended opens no statement. Only creates result sets. */
    private val carrier: PgStatement,
    private val cached: CachedQuery,
    private val parameters: ParameterList,
    private val timeoutMillis: Long,
) {
    private val answers = Answers(page.statementCount)

    fun send(): SQLException? {
        val executor = pg.queryExecutor
        // PgStatement.executeInternal, flag for flag. A composite is never described first or run a second time.
        var flags = 0
        val fetchSize = carrier.fetchSize
        if (fetchSize > 0 && !pg.autoCommit) flags = flags or QueryExecutor.QUERY_FORWARD_CURSOR
        cached.increaseExecuteCount()
        val threshold = pg.prepareThreshold
        if (threshold == 0 || cached.executeCount < threshold) flags = flags or QueryExecutor.QUERY_ONESHOT
        if (pg.autoCommit) flags = flags or QueryExecutor.QUERY_SUPPRESS_BEGIN
        if (pg.hintReadOnly()) flags = flags or QueryExecutor.QUERY_READ_ONLY_HINT
        if (pg.preferQueryMode == PreferQueryMode.SIMPLE) flags = flags or QueryExecutor.QUERY_EXECUTE_AS_SIMPLE
        val timer = if (timeoutMillis > 0) QueryTimer(pg) else null
        return try {
            if (timer != null) pg.addTimerTask(timer, timeoutMillis)
            executor.execute(cached.query, parameters, answers, 0, fetchSize, flags, pg.adaptiveFetch)
            null
        } catch (e: SQLException) {
            // "cached plan must not change result type": a pool that sees this evicts the connection, and with it the
            // named statement. It does not see this one, so the statement is given up here and parsed again
            if (e.sqlState == FEATURE_NOT_SUPPORTED) cached.query.close()
            e
        } finally {
            timer?.finish()
        }
    }

    /** [BatchExecutor.dispatch] over the kept answers: one callback per statement, in order. */
    fun dispatch(failures: MutableList<Throwable>) {
        var k = 0
        for (s in 0 until page.statementCount) {
            while (page.lastStatement[k] < s) k++
            if (s >= answers.count) throw CommandException("statement $s of ${page.statementCount} returned no result", null, page.sql, s)
            answer(k, s, failures)
        }
        if (answers.count > page.statementCount)
            throw CommandException("more results than the ${page.statementCount} statements written", null, page.sql)
    }

    /** The page was refused: the operations the keeper keeps learn what the server had answered them before that. */
    fun giveKnown() {
        val ignored = ArrayList<Throwable>(0)
        val answered = minOf(answers.count, page.statementCount)
        for (k in 0 until page.operationCount) {
            if (page.lastStatement[k] >= answered) break
            if (!keeper.keeps(page.operations[k])) continue
            try {
                for (s in page.firstStatementOf(k)..page.lastStatement[k]) answer(k, s, ignored)
            } catch (_: Exception) {
                // the refusal is what the caller is to see, and an answer that cannot be read is one not known
            }
        }
    }

    private fun answer(k: Int, s: Int, failures: MutableList<Throwable>) {
        val r = page.result
        val rows = answers.rows[s]
        val resultSet = if (rows == null) null else keeper.linked { carrier.createResultSet(answers.queries[s], answers.fields[s]!!, rows, answers.cursors[s]) }
        r.resultSet = resultSet
        r.updateCount = if (resultSet == null) answers.updateCounts[s] else -1
        r.statementIndex = s
        r.localIndex = s - page.firstStatementOf(k)
        try {
            page.operations[k].postprocess(r, failures)
        } catch (e: SQLException) {
            throw Translation.wrap(page, e, s)
        } finally {
            r.resultSet = null
            resultSet?.close()
        }
    }

    fun close() {
        try {
            pg.queryExecutor.releaseQuery(cached)
        } finally {
            carrier.close()
        }
    }

    private companion object {
        const val FEATURE_NOT_SUPPORTED = "0A000"
    }
}

/** The answers of one round trip, in the order the server gave them. */
private class Answers(statements: Int) : ResultHandlerBase() {
    /** May be more than there are statements: then the extra ones are counted and not kept. */
    var count = 0
    val queries = arrayOfNulls<Query>(statements)
    val fields = arrayOfNulls<Array<Field>>(statements)
    val rows = arrayOfNulls<List<Tuple>>(statements)
    val cursors = arrayOfNulls<ResultCursor>(statements)
    val updateCounts = LongArray(statements)

    override fun handleResultRows(fromQuery: Query, fields: Array<Field>, tuples: List<Tuple>, cursor: ResultCursor?) {
        val at = count++
        if (at >= queries.size) return
        queries[at] = fromQuery
        this.fields[at] = fields
        rows[at] = tuples
        cursors[at] = cursor
    }

    override fun handleCommandStatus(status: String, updateCount: Long, insertOID: Long) {
        val at = count++
        if (at < updateCounts.size) updateCounts[at] = updateCount
    }

    /** The driver hangs these on its statement, where the executor never looked for them. */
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
 * Whether the driver at run time has what the keeper calls once a page was sent. The JVM links a call when it first
 * runs, so a method another version of pgJDBC lacks would otherwise be missed after the server had the page. What is
 * called before that needs no check: it fails with nothing sent.
 */
internal object DriverShape {
    /** Throws the [LinkageError] the first missing method would. */
    fun check() {
        val int = Int::class.javaPrimitiveType!!
        val void = Void.TYPE
        method(QueryExecutor::class.java, "execute", void, Query::class.java, ParameterList::class.java, ResultHandler::class.java, int, int, int, Boolean::class.javaPrimitiveType!!)
        method(QueryExecutor::class.java, "releaseQuery", void, CachedQuery::class.java)
        method(PgStatement::class.java, "createResultSet", java.sql.ResultSet::class.java, Query::class.java, Array<Field>::class.java, List::class.java, ResultCursor::class.java)
        method(BaseConnection::class.java, "cancelQuery", void)
        method(BaseConnection::class.java, "purgeTimerTasks", void)
        method(Query::class.java, "close", void)
        handles(ResultHandler::class.java, Answers::class.java)
    }

    /** [owner] has the method with exactly these types. */
    fun method(owner: Class<*>, name: String, returns: Class<*>, vararg parameters: Class<*>) {
        val found = try {
            owner.getMethod(name, *parameters)
        } catch (_: NoSuchMethodException) {
            null
        }
        if (found == null || found.returnType != returns) throw NoSuchMethodError("${owner.name}.$name is not the method this was built against")
    }

    /** Every method of [contract] has a body in [handler], and what [handler] declares itself is still called. */
    fun handles(contract: Class<*>, handler: Class<*>) {
        for (called in contract.methods) {
            val body = handler.getMethod(called.name, *called.parameterTypes)
            if (Modifier.isAbstract(body.modifiers)) throw AbstractMethodError("${contract.name}.${called.name} has no body in ${handler.name}")
        }
        for (own in handler.declaredMethods) {
            if (own.name.startsWith("handle") && Modifier.isPublic(own.modifiers) && !own.isSynthetic) method(contract, own.name, own.returnType, *own.parameterTypes)
        }
    }
}
