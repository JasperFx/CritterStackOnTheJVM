package net.jasperfx.spikes

import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.weasel.*

import net.jasperfx.marten.*
import net.jasperfx.weasel.testing.Db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Q5 end to end against local PostgreSQL (localhost:15432, `docker compose up -d`), on the store of the command
 * pipeline's tests (`PipelineStore`, the schema `command_pipeline`). Identical inputs replay forever: the reads
 * change nothing and every command rolls back, so B/op is driver + library.
 *
 * - readRawJdbc, readRawJdbcThroughHikari: the read floor. Three queries in one composite, by hand.
 * - readLibraryOnConnection, readLibraryFutures, readLibraryThroughHikari: the library's batched read of the same.
 * - pipelineThroughHikari (#18): one command through a shared CommandPipeline: load composite (stream version + events),
 *   decide, append composite (the store's append + snapshot upsert), rollback. The decider allocates nothing of its own.
 *   Since #33 every attempt runs on a session, and the append is the store's own `mt_quick_append_events`.
 * - pipelineWithTimeoutThroughHikari (#33): the same with the store's command timeout, enforced by the driver's timer.
 * - sessionOpenClose (#33): a session opened from the store and closed, untouched: the fixed part of a session.
 *
 * The write floor of spike 1 is no longer here (#43). `rawJdbcComposite`, `rawJdbcThroughHikari`,
 * `rawJdbcNaiveArrays`, `libraryOnConnection`, `libraryThroughHikari`, `executeBatchLiterals` and `separateExecutes`
 * measured the Q1 commit shape (two upserts, a quick append of three events, a version check) on the spike's own
 * append operation, whose rented arrays the hand-written floors bound by position; that operation went with the
 * spike. Their numbers are recorded in `docs/spikes/01-batching-and-resiliency/FINDINGS.md` (Q5: the table of the
 * spike, and the table measured again on the store's own function).
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
open class EndToEndBenchmark {
    private lateinit var ds: HikariDataSource
    private val docA = UUID.randomUUID(); private val docB = UUID.randomUUID()
    private val verA = UUID.randomUUID(); private val verB = UUID.randomUUID()
    private val json = """{"name":"user","tags":["a","b"],"n":1}"""

    private fun props() = Properties().apply {
        setProperty("user", "postgres"); setProperty("password", "postgres"); setProperty("autosave", "never")
        setProperty("binaryTransfer", "true"); setProperty("binaryTransferEnable", "UUID_ARRAY"); setProperty("tcpKeepAlive", "true")
        setProperty("socketTimeout", "30")
    }

    // ---- reads ----
    private lateinit var readConn: Connection
    private val readStream = UUID.fromString("00000000-0000-0000-0000-00000000feed")
    private val readSql = "select data::text from command_pipeline.mt_doc_target where id = ?;select data::text from command_pipeline.mt_doc_user where id = ?;select version from command_pipeline.mt_streams where id = ?"
    private lateinit var readQuery: BatchedQuery
    private lateinit var readQueryHikari: BatchedQuery

    /** Handlers that keep their own result: no future, no boxing. */
    class JsonInto(val table: DbObjectName, val id: UUID) : QueryHandler<Any> {
        @JvmField var value: String? = null
        override fun configureCommand(builder: CommandBuilder) { builder.append("select data::text from ").appendIdentifier(table).append(" where id = ").appendParameter(id) }
        override fun handle(rs: java.sql.ResultSet, index: Int): Any? { value = if (rs.next()) rs.getString(1) else null; return null }
    }
    class VersionInto(val id: UUID) : QueryHandler<Any> {
        @JvmField var value = -1L
        override fun configureCommand(builder: CommandBuilder) { builder.append("select version from command_pipeline.mt_streams where id = ").appendParameter(id) }
        override fun handle(rs: java.sql.ResultSet, index: Int): Any? { value = if (rs.next()) rs.getLong(1) else -1; return null }
    }
    private lateinit var h1: JsonInto
    private lateinit var h2: JsonInto
    private lateinit var h3: VersionInto

    // ---- the command pipeline (#18) ----
    private val pipelineStream = UUID.fromString("00000000-0000-0000-0000-0000000018ff")
    private lateinit var pipeline: CommandPipeline
    private lateinit var pipelineWithTimeout: CommandPipeline
    private lateinit var store: DocumentStore

    /** A decider that allocates nothing: a constant event, a constant snapshot, small (cached) boxed longs as state. */
    object CountingDecider : Decider<UUID, Long> {
        private val deposited = listOf(NewEvent("deposited", "{\"amount\":1}"))
        override fun streamId(command: UUID): UUID = command
        override fun initial(): Long = 0L
        override fun evolve(state: Long, type: String, json: String): Long = state + 1
        override fun decide(command: UUID, state: Long): List<NewEvent> = deposited
        override fun snapshot(state: Long): String = "{\"balance\":1}"
    }

    @Setup
    fun setup() {
        val url = "jdbc:postgresql://localhost:15432/spike"
        PipelineStore.reset() // the store's own schema objects in `command_pipeline`, and the two document tables
        ds = HikariDataSource(HikariConfig().apply { jdbcUrl = url; dataSourceProperties = props(); maximumPoolSize = 2 })

        // Committed rows for the read benchmarks.
        DriverManager.getConnection(url, props()).use { c ->
            Db.execOn(c, "insert into command_pipeline.mt_doc_target (id, data, mt_version) values (?, ?::jsonb, ?) on conflict (id) do nothing", docA, json, verA)
            Db.execOn(c, "insert into command_pipeline.mt_doc_user (id, data, mt_version) values (?, ?::jsonb, ?) on conflict (id) do nothing", docB, json, verB)
            Db.execOn(c, "insert into command_pipeline.mt_streams (id, version) values (?, 12) on conflict (id) do nothing", readStream)
        }
        readConn = DriverManager.getConnection(url, props())
        h1 = JsonInto(PipelineStore.TARGET, docA); h2 = JsonInto(PipelineStore.USER, docB); h3 = VersionInto(readStream)
        readQuery = BatchedQuery(SingleConnectionDataSource(readConn), RetryPolicy(), CompositeCache())
        readQueryHikari = BatchedQuery(ds, RetryPolicy(), CompositeCache())

        // One committed event, so every load folds one; the benchmark's own commands roll back.
        DriverManager.getConnection(url, props()).use { c -> Db.execOn(c, "delete from command_pipeline.mt_events where stream_id = ?", pipelineStream); Db.execOn(c, "delete from command_pipeline.mt_streams where id = ?", pipelineStream) }
        PipelineStore.pipeline(ds).handle(CountingDecider, pipelineStream)
        store = PipelineStore.over(ds)
        pipeline = PipelineStore.pipelineBuilder(ds).transactionStrategy(OwnedTransactions(ds).also { it.rollbackInsteadOfCommit = true }).build()
        // The same, with the store's command timeout (5 s) on every statement: what the driver's query timer costs (#33)
        pipelineWithTimeout = PipelineStore.pipelineBuilder(ds).sessionOptions(SessionOptions.DEFAULTS)
            .transactionStrategy(OwnedTransactions(ds).also { it.rollbackInsteadOfCommit = true }).build()
    }

    @TearDown
    fun tearDown() { readConn.close(); ds.close() }

    /** Read floor: three queries, one composite, by hand. */
    @Benchmark
    fun readRawJdbc(bh: Blackhole) {
        readConn.prepareStatement(readSql).use { ps ->
            ps.setObject(1, docA); ps.setObject(2, docB); ps.setObject(3, readStream)
            ps.execute()
            ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getString(1)) }; ps.moreResults
            ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getString(1)) }; ps.moreResults
            ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getLong(1)) }
        }
    }

    /** Read floor through HikariCP (autocommit on, like the library's read path). */
    @Benchmark
    fun readRawJdbcThroughHikari(bh: Blackhole) {
        ds.connection.use { c ->
            c.autoCommit = true
            c.prepareStatement(readSql).use { ps ->
                ps.setObject(1, docA); ps.setObject(2, docB); ps.setObject(3, readStream)
                ps.execute()
                ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getString(1)) }; ps.moreResults
                ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getString(1)) }; ps.moreResults
                ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getLong(1)) }
            }
        }
    }

    /** The library's batched read on the same connection, handlers keeping their own results. */
    @Benchmark
    fun readLibraryOnConnection(bh: Blackhole) {
        val q = readQuery
        q.reset(); q.enlist(h1); q.enlist(h2); q.enlist(h3)
        q.executeOn(readConn)
        bh.consume(h1.value); bh.consume(h2.value); bh.consume(h3.value)
    }

    /** Same, with a CompletableFuture per item (the convenience API). */
    @Benchmark
    fun readLibraryFutures(bh: Blackhole) {
        val q = readQuery
        q.reset(); bh.consume(q.add(h1)); bh.consume(q.add(h2)); bh.consume(q.add(h3))
        q.executeOn(readConn)
    }

    /** The full read path: pool checkout, read retry loop, execute, close. */
    @Benchmark
    fun readLibraryThroughHikari(bh: Blackhole) {
        val q = readQueryHikari
        q.reset(); q.enlist(h1); q.enlist(h2); q.enlist(h3)
        q.execute()
        bh.consume(h3.value)
    }

    @Benchmark
    fun pipelineThroughHikari(bh: Blackhole) {
        bh.consume(pipeline.handle(CountingDecider, pipelineStream).version)
    }

    @Benchmark
    fun pipelineWithTimeoutThroughHikari(bh: Blackhole) {
        bh.consume(pipelineWithTimeout.handle(CountingDecider, pipelineStream).version)
    }

    /** What a session costs before it does anything (#33): opened and closed, with no connection taken. */
    @Benchmark
    fun sessionOpenClose(bh: Blackhole) {
        store.lightweightSession().use { bh.consume(it) }
    }
}

/** Hands out one connection and never closes it, so the library's read runs on the read floor's connection. */
class SingleConnectionDataSource(private val c: Connection) : javax.sql.DataSource {
    override fun getConnection(): Connection = c
    override fun getConnection(username: String?, password: String?): Connection = c
    override fun getLogWriter(): java.io.PrintWriter? = null
    override fun setLogWriter(out: java.io.PrintWriter?) {}
    override fun setLoginTimeout(seconds: Int) {}
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): java.util.logging.Logger = java.util.logging.Logger.getGlobal()
    override fun <T : Any?> unwrap(iface: Class<T>?): T = throw UnsupportedOperationException()
    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}
