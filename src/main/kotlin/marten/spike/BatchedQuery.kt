package marten.spike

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
    private class Item<T>(val handler: QueryHandler<T>, val future: CompletableFuture<T?>)

    private val items = ArrayList<Item<*>>()
    var lastAttempts = 0; private set

    fun <T> add(handler: QueryHandler<T>): CompletableFuture<T?> {
        val f = CompletableFuture<T?>()
        items.add(Item(handler, f))
        return f
    }

    fun execute() {
        val builder = CommandBuilder()
        for (item in items) { builder.startNewCommand(); item.handler.configureCommand(builder) }
        val sql = builder.compose(cache)
        var conn: Connection? = null
        var next = 0
        try {
            val ps = policy.runRead { attempt ->
                lastAttempts = attempt
                conn?.let { runCatching { it.close() } }
                conn = null
                val c = dataSource.connection
                conn = c
                c.autoCommit = true
                val ps = c.prepareStatement(sql)
                builder.bind(ps)
                ps.execute() to ps
            }
            var isRs = ps.first
            val stmt = ps.second
            for ((i, item) in items.withIndex()) {
                next = i
                @Suppress("UNCHECKED_CAST")
                val it = item as Item<Any?>
                var value: Any? = null
                for (k in 0 until it.handler.statementCount) {
                    if (!isRs) throw IllegalStateException("There is no next result to read over.")
                    stmt.resultSet.use { rs -> value = it.handler.handle(rs, k) }
                    isRs = stmt.moreResults
                }
                it.future.complete(value)
                next = i + 1
            }
        } catch (e: Throwable) {
            for (i in next until items.size) items[i].future.completeExceptionally(e)
            throw e
        } finally {
            conn?.let { runCatching { it.close() } }
        }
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
