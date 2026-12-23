package net.jasperfx.spikes

import net.jasperfx.marten.testing.SpikeStore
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
 * Q5 end to end against local PostgreSQL (localhost:15432, `docker compose up -d`). The Q1 commit shape: two upserts,
 * a quick append of 3 events with uuid[]/varchar[]/jsonb[]/bigint[] parameters through the store's own function (#33),
 * a version-check select. Every variant ROLLS BACK, so identical inputs replay forever and the caller allocates nothing
 * per iteration: B/op is driver + library.
 *
 * - rawJdbcComposite: the floor. The same composite text, the same parameter objects, the same result decoding, by
 *   hand on one PreparedStatement. Everything the library adds is the difference from this line.
 * - rawJdbcNaiveArrays: what a hand-writer gets with plain JDBC arrays (createArrayOf + getArray), for scale.
 * - libraryOnConnection: UnitOfWork build + executePage + dispatch + rollback + reset, on the same raw connection.
 * - libraryThroughHikari: the full BatchExecutor.execute path: pool checkout, retry loop, phases, rollback, close.
 * - pipelineThroughHikari (#18): one command through a shared CommandPipeline: load composite (stream version + events),
 *   decide, append composite (quick append + snapshot upsert), rollback. The decider allocates nothing of its own.
 *   Since #33 every attempt runs on a session, and the append is the store's own `mt_quick_append_events`.
 * - pipelineWithTimeoutThroughHikari (#33): the same with the store's command timeout, enforced by the driver's timer.
 * - sessionOpenClose (#33): a session opened from the store and closed, untouched: the fixed part of a session.
 * - executeBatchLiterals: Statement.addBatch with literals for the writes (executeBatch discards results), then the
 *   select separately: two round trips plus rollback.
 * - separateExecutes: four PreparedStatements, four round trips, plus rollback.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
open class EndToEndBenchmark {
    private lateinit var conn: Connection
    private lateinit var ds: HikariDataSource
    private lateinit var executor: BatchExecutor
    private lateinit var hikariExecutor: BatchExecutor
    private val rentals = ArrayRentals()
    private lateinit var ops: List<StorageOperation>
    private lateinit var append: QuickAppendEvents
    private val uow = UnitOfWork(cache = CompositeCache())
    private lateinit var compositeSql: String
    private val stream = UUID.fromString("00000000-0000-0000-0000-00000000beef")
    private val docA = UUID.randomUUID(); private val docB = UUID.randomUUID()
    private val verA = UUID.randomUUID(); private val verB = UUID.randomUUID()
    private val json = """{"name":"user","tags":["a","b"],"n":1}"""
    private val decoded = LongArray(8)
    private lateinit var eventIds: Array<UUID>
    private val eventTypes = arrayOf("member_joined", "member_joined", "member_joined")
    private val eventBodies = arrayOf("""{"m":"a"}""", """{"m":"b"}""", """{"m":"c"}""")

    /** The append's composite parameters since #33: the stream, the tenant, ids, types, bodies, timestamps. */
    private val tenant = "*DEFAULT*"

    private fun props() = Properties().apply {
        setProperty("user", "postgres"); setProperty("password", "postgres"); setProperty("autosave", "never")
        setProperty("binaryTransfer", "true"); setProperty("binaryTransferEnable", "UUID_ARRAY"); setProperty("tcpKeepAlive", "true")
        setProperty("socketTimeout", "30")
    }

    // ---- reads ----
    private lateinit var readConn: Connection
    private val readStream = UUID.fromString("00000000-0000-0000-0000-00000000feed")
    private val readSql = "select data::text from mt_doc_target where id = ?;select data::text from mt_doc_user where id = ?;select version from mt_streams where id = ?"
    private lateinit var readQuery: BatchedQuery
    private lateinit var readQueryHikari: BatchedQuery

    /** Handlers that keep their own result: no future, no boxing. */
    class JsonInto(val table: Identifier, val id: UUID) : QueryHandler<Any> {
        constructor(table: String, id: UUID) : this(Identifier.of(table), id)
        @JvmField var value: String? = null
        override fun configureCommand(builder: CommandBuilder) { builder.append("select data::text from ").appendIdentifier(table).append(" where id = ").appendParameter(id) }
        override fun handle(rs: java.sql.ResultSet, index: Int): Any? { value = if (rs.next()) rs.getString(1) else null; return null }
    }
    class VersionInto(val id: UUID) : QueryHandler<Any> {
        @JvmField var value = -1L
        override fun configureCommand(builder: CommandBuilder) { builder.append("select version from mt_streams where id = ").appendParameter(id) }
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
        SpikeStore.reset() // the store's own schema objects in `public`, and the two document tables
        conn = DriverManager.getConnection(url, props())
        conn.autoCommit = false
        executor = BatchExecutor(SingleConnectionDataSource(conn))
        ds = HikariDataSource(HikariConfig().apply { jdbcUrl = url; dataSourceProperties = props(); maximumPoolSize = 2 })
        hikariExecutor = BatchExecutor(ds).also { it.rollbackInsteadOfCommit = true }

        eventIds = Array(3) { UUID.randomUUID() }
        val ids = rentals.rentUuids(3); val types = rentals.rentStrings(3); val bodies = rentals.rentStrings(3); val ts = rentals.rentLongs(3)
        for (i in 0 until 3) { ids[i] = eventIds[i]; types[i] = eventTypes[i]; bodies[i] = eventBodies[i]; ts[i] = 1_700_000_000_000L + i }
        append = QuickAppendEvents(SpikeStore.options, stream, ids, types, bodies, ts, null)
        ops = listOf(
            UpsertDocument(SpikeStore.TARGET, docA, json, verA),
            UpsertDocument(SpikeStore.USER, docB, json, verB),
            append,
            AssertStreamVersion(SpikeStore.options, stream, 3), // every iteration rolls back, so the stream is always new and ends at 3
        )
        for (op in ops) uow.add(op)
        uow.build()
        compositeSql = uow.page(0).sql
        uow.reset()

        // Committed rows for the read benchmarks.
        DriverManager.getConnection(url, props()).use { c ->
            Db.execOn(c, "insert into mt_doc_target (id, data, mt_version) values (?, ?::jsonb, ?) on conflict (id) do nothing", docA, json, verA)
            Db.execOn(c, "insert into mt_doc_user (id, data, mt_version) values (?, ?::jsonb, ?) on conflict (id) do nothing", docB, json, verB)
            Db.execOn(c, "insert into mt_streams (id, version) values (?, 12) on conflict (id) do nothing", readStream)
        }
        readConn = DriverManager.getConnection(url, props())
        h1 = JsonInto("mt_doc_target", docA); h2 = JsonInto("mt_doc_user", docB); h3 = VersionInto(readStream)
        readQuery = BatchedQuery(SingleConnectionDataSource(readConn), RetryPolicy(), CompositeCache())
        readQueryHikari = BatchedQuery(ds, RetryPolicy(), CompositeCache())

        // One committed event, so every load folds one; the benchmark's own commands roll back.
        DriverManager.getConnection(url, props()).use { c -> Db.execOn(c, "delete from mt_events where stream_id = ?", pipelineStream); Db.execOn(c, "delete from mt_streams where id = ?", pipelineStream) }
        SpikeStore.pipeline(ds).handle(CountingDecider, pipelineStream)
        store = SpikeStore.over(ds)
        pipeline = SpikeStore.pipelineBuilder(ds).transactionStrategy(OwnedTransactions(ds).also { it.rollbackInsteadOfCommit = true }).build()
        // The same, with the store's command timeout (5 s) on every statement: what the driver's query timer costs (#33)
        pipelineWithTimeout = SpikeStore.pipelineBuilder(ds).sessionOptions(SessionOptions.DEFAULTS)
            .transactionStrategy(OwnedTransactions(ds).also { it.rollbackInsteadOfCommit = true }).build()
    }

    @TearDown
    fun tearDown() { conn.close(); readConn.close(); ds.close() }

    /** The write floor through HikariCP: attributes Hikari's own bytes. */
    @Benchmark
    fun rawJdbcThroughHikari(bh: Blackhole) {
        ds.connection.use { c ->
            c.autoCommit = false
            c.prepareStatement(compositeSql).use { ps ->
                ps.setObject(1, docA); ps.setString(2, json); ps.setObject(3, verA)
                ps.setObject(4, docB); ps.setString(5, json); ps.setObject(6, verB)
                ps.setObject(7, stream); ps.setString(8, tenant); ps.setObject(9, append.ids); ps.setObject(10, append.types)
                ps.setObject(11, append.bodies); ps.setObject(12, append.timestamps)
                ps.setObject(13, stream)
                ps.execute()
                bh.consume(ps.largeUpdateCount); ps.moreResults
                bh.consume(ps.largeUpdateCount); ps.moreResults
                ps.resultSet.let { rs -> rs.next(); bh.consume(PgArrays.decodeLongs(rs.getBytes(1), decoded)) }; ps.moreResults
                ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getLong(1)) }
            }
            c.rollback()
        }
    }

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
    fun rawJdbcComposite(bh: Blackhole) {
        val c = conn
        c.prepareStatement(compositeSql).use { ps ->
            ps.setObject(1, docA); ps.setString(2, json); ps.setObject(3, verA)
            ps.setObject(4, docB); ps.setString(5, json); ps.setObject(6, verB)
            ps.setObject(7, stream); ps.setString(8, tenant); ps.setObject(9, append.ids); ps.setObject(10, append.types)
            ps.setObject(11, append.bodies); ps.setObject(12, append.timestamps)
            ps.setObject(13, stream)
            ps.execute()
            bh.consume(ps.largeUpdateCount); ps.moreResults
            bh.consume(ps.largeUpdateCount); ps.moreResults
            ps.resultSet.let { rs -> rs.next(); bh.consume(PgArrays.decodeLongs(rs.getBytes(1), decoded)) }; ps.moreResults
            ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getLong(1)) }
        }
        c.rollback()
    }

    @Benchmark
    fun rawJdbcNaiveArrays(bh: Blackhole) {
        val c = conn
        c.prepareStatement(compositeSql).use { ps ->
            ps.setObject(1, docA); ps.setString(2, json); ps.setObject(3, verA)
            ps.setObject(4, docB); ps.setString(5, json); ps.setObject(6, verB)
            ps.setObject(7, stream); ps.setString(8, tenant)
            ps.setArray(9, c.createArrayOf("uuid", eventIds)); ps.setArray(10, c.createArrayOf("text", eventTypes))
            ps.setArray(11, c.createArrayOf("text", eventBodies))
            ps.setObject(12, longArrayOf(1_700_000_000_000L, 1_700_000_000_001L, 1_700_000_000_002L))
            ps.setObject(13, stream)
            ps.execute()
            bh.consume(ps.largeUpdateCount); ps.moreResults
            bh.consume(ps.largeUpdateCount); ps.moreResults
            ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getArray(1).array) }; ps.moreResults
            ps.resultSet.let { rs -> rs.next(); bh.consume(rs.getLong(1)) }
        }
        c.rollback()
    }

    @Benchmark
    fun libraryOnConnection(bh: Blackhole) {
        val u = uow
        for (i in ops.indices) u.add(ops[i])
        u.build()
        executor.executePage(conn, u.page(0), u.failures)
        bh.consume(append.sequences[0])
        conn.rollback()
        u.reset()
    }

    @Benchmark
    fun libraryThroughHikari(bh: Blackhole) {
        val u = uow
        for (i in ops.indices) u.add(ops[i])
        hikariExecutor.execute(u)
        bh.consume(append.sequences[0])
        u.reset()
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

    @Benchmark
    fun executeBatchLiterals(bh: Blackhole) {
        val c = conn
        c.createStatement().use { s ->
            s.addBatch("insert into mt_doc_target (id, data, mt_version) values ('$docA', '$json', '$verA') on conflict (id) do update set data = excluded.data, mt_version = excluded.mt_version, mt_last_modified = now()") // sql-gate: the literal-SQL comparator measures exactly this; generated UUIDs and constant JSON
            s.addBatch("insert into mt_doc_user (id, data, mt_version) values ('$docB', '$json', '$verB') on conflict (id) do update set data = excluded.data, mt_version = excluded.mt_version, mt_last_modified = now()") // sql-gate: the literal-SQL comparator measures exactly this; generated UUIDs and constant JSON
            s.addBatch("select mt_quick_append_events('$stream'::uuid, null::varchar, '*DEFAULT*', '{${eventIds.joinToString(",")}}'::uuid[], '{${eventTypes.joinToString(",")}}'::varchar[], null::varchar[], array['${eventBodies[0]}','${eventBodies[1]}','${eventBodies[2]}']::jsonb[], null::bytea[], array[to_timestamp(1700000000.000), to_timestamp(1700000000.001), to_timestamp(1700000000.002)], null::bigint)") // sql-gate: the literal-SQL comparator measures exactly this; generated UUIDs and constant JSON
            bh.consume(s.executeBatch())
        }
        c.prepareStatement("select version from mt_streams where id = ?").use { ps -> ps.setObject(1, stream); ps.executeQuery().use { rs -> rs.next(); bh.consume(rs.getLong(1)) } }
        c.rollback()
    }

    @Benchmark
    fun separateExecutes(bh: Blackhole) {
        val c = conn
        val parts = compositeSql.split(';') // allocation outside the driver; hoisting it would not change the RTT story
        c.prepareStatement(parts[0]).use { ps -> ps.setObject(1, docA); ps.setString(2, json); ps.setObject(3, verA); bh.consume(ps.executeUpdate()) }
        c.prepareStatement(parts[1]).use { ps -> ps.setObject(1, docB); ps.setString(2, json); ps.setObject(3, verB); bh.consume(ps.executeUpdate()) }
        c.prepareStatement(parts[2]).use { ps ->
            ps.setObject(1, stream); ps.setString(2, tenant); ps.setObject(3, append.ids); ps.setObject(4, append.types)
            ps.setObject(5, append.bodies); ps.setObject(6, append.timestamps)
            ps.executeQuery().use { rs -> rs.next(); bh.consume(PgArrays.decodeLongs(rs.getBytes(1), decoded)) }
        }
        c.prepareStatement(parts[3]).use { ps -> ps.setObject(1, stream); ps.executeQuery().use { rs -> rs.next(); bh.consume(rs.getLong(1)) } }
        c.rollback()
    }
}

/** Hands out one connection and never closes it, so the library path runs on the floor's connection. */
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
