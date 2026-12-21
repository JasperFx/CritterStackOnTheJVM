package critterstack.storage

import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.CompletableFuture
import javax.sql.DataSource

/** Marten's `IQueryHandler<T>`: writes its SQL, then reads its own result set(s), in order. */
interface QueryHandler<T> {
    fun configureCommand(builder: CommandBuilder)
    /** Result sets this handler reads (statements it wrote). */
    val statementCount: Int get() = 1
    /** Read result set [index] (0-based, within this handler). Return the value after the last one. */
    fun handle(rs: ResultSet, index: Int): T?
}

/**
 * `IBatchedQuery`: N queries, ONE composite, ONE round trip. The read retry boundary covers acquiring the connection
 * and `execute()` only (statement 14). pgJDBC reads every result into memory inside `execute()`, so on the JVM
 * "opening the cursor" and "receiving all rows" are the same step; reading the in-memory results is outside the
 * boundary and never retried. On any failure every unread item completes exceptionally (#6034).
 */
class BatchedQuery(
    private val dataSource: DataSource,
    private val policy: RetryPolicy = RetryPolicy(),
    private val cache: CompositeCache? = null,
) {
    // Reused across execute() calls through reset(): no per-batch builder, list or array.
    private val builder = CommandBuilder()
    private val handlers = ArrayList<QueryHandler<*>>()
    private val futures = ArrayList<CompletableFuture<Any?>?>()
    private var statement: java.sql.PreparedStatement? = null
    private var firstIsResultSet = false
    var lastAttempts = 0; private set

    /** Enlist a handler and get a future for its value (allocates the future: it is the caller's handle). */
    fun <T> add(handler: QueryHandler<T>): CompletableFuture<T?> {
        val f = CompletableFuture<T?>()
        handlers.add(handler)
        @Suppress("UNCHECKED_CAST")
        futures.add(f as CompletableFuture<Any?>)
        return f
    }

    /** Enlist a handler that keeps its own result (no future): the allocation-free form. */
    fun enlist(handler: QueryHandler<*>) { handlers.add(handler); futures.add(null) }

    /** Clear for reuse. */
    fun reset() { handlers.clear(); futures.clear(); builder.reset() }

    private fun build(): String {
        builder.reset()
        for (i in handlers.indices) { builder.startNewCommand(); handlers[i].configureCommand(builder) }
        return builder.compose(cache)
    }

    /** Through the data source, with the read retry around acquiring the connection and `execute()`. */
    fun execute() {
        val sql = build()
        var conn: Connection? = null
        try {
            policy.runRead { attempt ->
                lastAttempts = attempt
                conn?.let { runCatching { it.close() } }
                conn = null
                val c = dataSource.connection
                conn = c
                c.autoCommit = true
                open(c, sql)
            }
            readAll()
        } catch (e: Throwable) {
            failFrom(0, e) // futures already completed are unaffected
            throw e
        } finally {
            statement?.let { runCatching { it.close() } }
            statement = null
            conn?.let { runCatching { it.close() } }
        }
    }

    /** On a connection the caller owns (no retry: the caller owns the connection's fate). */
    fun executeOn(c: Connection) {
        val sql = build()
        try {
            open(c, sql)
            readAll()
        } catch (e: Throwable) {
            failFrom(0, e); throw e
        } finally {
            statement?.let { runCatching { it.close() } }
            statement = null
        }
    }

    private fun open(c: Connection, sql: String) {
        val ps = c.prepareStatement(sql)
        statement = ps
        builder.bind(ps)
        firstIsResultSet = ps.execute()
    }

    private fun readAll() {
        val stmt = statement!!
        var isRs = firstIsResultSet
        for (i in handlers.indices) {
            @Suppress("UNCHECKED_CAST")
            val h = handlers[i] as QueryHandler<Any?>
            var value: Any? = null
            try {
                for (k in 0 until h.statementCount) {
                    if (!isRs) throw IllegalStateException("There is no next result to read over.")
                    stmt.resultSet.use { rs -> value = h.handle(rs, k) }
                    isRs = stmt.moreResults
                }
            } catch (e: Throwable) {
                failFrom(i, e); throw e
            }
            futures[i]?.complete(value)
        }
    }

    private fun failFrom(first: Int, e: Throwable) {
        for (i in first until futures.size) futures[i]?.let { if (!it.isDone) it.completeExceptionally(e) }
    }
}

/** Simple handlers for tests and benchmarks. */
class LoadJson(val table: String, val id: java.util.UUID) : QueryHandler<String> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select data::text from ").append(table).append(" where id = ").appendParameter(id) }
    override fun handle(rs: ResultSet, index: Int): String? = if (rs.next()) rs.getString(1) else null
}

class StreamVersion(val id: java.util.UUID) : QueryHandler<Long> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select version from mt_streams where id = ").appendParameter(id) }
    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}

class CountRows(val table: String) : QueryHandler<Long> {
    override fun configureCommand(builder: CommandBuilder) { builder.append("select count(*) from ").append(table) }
    override fun handle(rs: ResultSet, index: Int): Long? = if (rs.next()) rs.getLong(1) else null
}

/** A handler that writes TWO statements (Include-style) and reads both. */
class TwoStatementHandler(val first: String, val second: String) : QueryHandler<Pair<Long, Long>> {
    private var a = 0L
    override val statementCount get() = 2
    override fun configureCommand(builder: CommandBuilder) { builder.append(first); builder.startNewCommand(); builder.append(second) }
    override fun handle(rs: ResultSet, index: Int): Pair<Long, Long>? {
        rs.next()
        return if (index == 0) { a = rs.getLong(1); null } else a to rs.getLong(1)
    }
}
