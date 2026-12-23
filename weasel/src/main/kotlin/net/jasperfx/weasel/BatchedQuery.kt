package net.jasperfx.weasel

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
 *
 * The connection comes from a [TransactionStrategy]'s [TransactionStrategy.read] (#10): with the default
 * [OwnedTransactions] a pooled connection in autocommit (no BEGIN, no COMMIT: one round trip), and under a joined
 * strategy the caller's transaction's connection, so the read sees that transaction's own writes. Reads are re-run
 * only while the strategy owns the transaction.
 *
 * Not thread-safe, by design: like Marten's `IBatchedQuery`, a batch is one caller's, built, executed and reset by that
 * caller (it reuses its builder, handler list and read work, so an execution allocates nothing of its own). Never share
 * one across threads or hold one per store (#18).
 */
class BatchedQuery(
    private val strategy: TransactionStrategy,
    private val policy: RetryPolicy,
    private val cache: CompositeCache?,
) {
    /** Owned connections from [dataSource], the default read retry, no composite cache. */
    constructor(dataSource: DataSource) : this(OwnedTransactions(dataSource), RetryPolicy(), null)
    constructor(dataSource: DataSource, policy: RetryPolicy) : this(OwnedTransactions(dataSource), policy, null)
    constructor(dataSource: DataSource, policy: RetryPolicy, cache: CompositeCache?) : this(OwnedTransactions(dataSource), policy, cache)
    constructor(strategy: TransactionStrategy) : this(strategy, RetryPolicy(), null)

    // Reused across execute() calls through reset(): no per-batch builder, list or array.
    private val builder = CommandBuilder()
    private val handlers = ArrayList<QueryHandler<*>>()
    private val futures = ArrayList<CompletableFuture<Any?>?>()
    private var statement: java.sql.PreparedStatement? = null
    private var firstIsResultSet = false
    var lastAttempts = 0; private set

    /** The limit on the round trip, in milliseconds; 0 for none. See [BatchExecutor.commandTimeoutMillis]. */
    @JvmField var commandTimeoutMillis: Long = 0

    /** Where the composite's SQL is written at debug level, without its bound values; null for nowhere. */
    @JvmField var sqlLogger: System.Logger? = null

    /** Told the composite's SQL before each round trip ([StoreObserver.executing]). [StoreObserver.NONE] by default. */
    @JvmField var observer: StoreObserver = StoreObserver.NONE

    /** How many handlers are enlisted. */
    val size: Int get() = handlers.size

    // The read's work, allocated once (see BatchExecutor): an execution allocates nothing of its own.
    private var sql: String = ""
    private var reading = false
    private val readWork = ConnectionWork<Any?> { c ->
        try {
            open(c, sql)
            reading = true // from here on a failure is ours or the handlers', and never re-run
            readAll()
        } finally {
            statement?.let { runCatching { it.close() } }
            statement = null
        }
        null
    }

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

    /** Through the strategy, with the read retry around acquiring the connection and `execute()`. */
    fun execute() {
        sql = build()
        val owns = strategy.ownsTransaction()
        try {
            var attempt = 1
            while (true) {
                lastAttempts = attempt
                reading = false
                try {
                    strategy.read(attempt, readWork)
                    break
                } catch (e: Exception) {
                    if (reading || !owns || !policy.shouldRetryRead(e, attempt)) throw e
                }
                policy.pause(attempt++)
            }
        } catch (e: Throwable) {
            failFrom(0, e) // futures already completed are unaffected
            throw e
        } finally {
            sql = ""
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
        observer.executing(sql)
        val log = sqlLogger
        if (log != null && log.isLoggable(System.Logger.Level.DEBUG)) log.log(System.Logger.Level.DEBUG, sql)
        val ps = c.prepareStatement(sql)
        statement = ps
        CommandTimeouts.apply(ps, commandTimeoutMillis)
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
