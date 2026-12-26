package net.jasperfx.spikes

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.query.*
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.marten.testing.queries.InteropQueryChild
import net.jasperfx.marten.testing.queries.InteropQueryInner
import net.jasperfx.marten.testing.queries.InteropQuerySummary
import net.jasperfx.marten.testing.queries.InteropQueryTarget
import net.jasperfx.marten.testing.queries.QueryFixtures
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import org.postgresql.util.PGobject
import java.sql.Connection
import java.util.concurrent.TimeUnit

/*
 * The query DSL spike (#28): what it costs to build a query and its SQL, against the raw-JDBC floor. The three
 * canonical queries: a nested member comparison, a child-collection `any`, a flat `select` projection.
 *
 *   QueryBuildBenchmark       no database round trip, nanoseconds. For each query:
 *     <query>Floor            hand-written JDBC before the statement is sent: a constant text and the value to bind
 *     <query>Filter           the caller's expression alone, in Kotlin (property references): the filter or the bindings
 *     <query>Statement        a query built before, written out: members resolved through the serializer, the text built
 *     <query>Build            both: the query from nothing to its text and parameters, as a caller pays on every call
 *     jsonNamesOfOneClass     `serializer.jsonNames(type)` alone
 *   QueryBuildJavaBenchmark   (Java, beside this file) the same from Java's forms, where a member is a method reference
 *                             read from its SerializedLambda at every call
 *   QueryRoundTripBenchmark   with the database (one connection, localhost), microseconds. For each query:
 *     <query>RawJdbc          the same text on a PreparedStatement, the same value, the rows read by the store's serializer
 *     <query>Dsl              the query built and run: `…toList()`
 *
 * The store is in the schema `bench_query_dsl`, with the eight documents of the interop catalogue.
 *
 *   ./gradlew :spikes:jmh -Pjmh.includes=Query
 *
 * The numbers: docs/spikes/query-dsl/FINDINGS.md.
 */

private typealias T = InteropQueryTarget
private typealias I = InteropQueryInner
private typealias C = InteropQueryChild
private typealias S = InteropQuerySummary

internal const val BENCH_SCHEMA = "bench_query_dsl"

/** The store both benchmarks query, over one connection, and a query session on it. */
internal class BenchStore : AutoCloseable {
    private val connection = SingleConnectionDataSource(TestDataSource())
    val store: DocumentStore
    val session: QuerySession

    init {
        TestDataSource().connection.use { c -> c.createStatement().use { it.execute("drop schema if exists bench_query_dsl cascade") } }
        store = QueryFixtures.configure(StoreOptions.builder(connection).databaseSchemaName(BENCH_SCHEMA)).buildStore()
        QueryFixtures.seed(store)
        session = store.querySession()
    }

    override fun close() {
        session.close()
        store.close()
        connection.close()
    }
}

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
open class QueryBuildBenchmark {
    private lateinit var bench: BenchStore
    private lateinit var session: QuerySession
    private lateinit var nested: DocumentQuery<T>
    private lateinit var any: DocumentQuery<T>
    private lateinit var flat: ProjectedQuery<S>
    private var number = 5

    @Setup
    fun setup() {
        bench = BenchStore()
        session = bench.session
        nested = session.query<T>().where(T::inner / I::number gt number)
        any = session.query<T>().where(T::children any (C::number gt number))
        flat = session.query<T>().select(S::class.java, S::name from T::name, S::number from T::number)
    }

    @TearDown
    fun tearDown() = bench.close()

    /** What the store's serializer takes to say the stored names of one class: asked once for each Java method reference. */
    @Benchmark
    fun jsonNamesOfOneClass(bh: Blackhole) = bh.consume(bench.store.serializer.jsonNames(T::class.java))

    // ---- a nested member comparison ----

    @Benchmark
    fun nestedGtFloor(bh: Blackhole) {
        bh.consume(NESTED_SQL)
        bh.consume(number)
    }

    @Benchmark
    fun nestedGtFilter(bh: Blackhole) = bh.consume(T::inner / I::number gt number)

    @Benchmark
    fun nestedGtStatement(bh: Blackhole) = bh.consume(nested.toCommand())

    @Benchmark
    fun nestedGtBuild(bh: Blackhole) = bh.consume(session.query<T>().where(T::inner / I::number gt number).toCommand())

    // ---- a child-collection any ----

    @Benchmark
    fun anyGtFloor(bh: Blackhole) {
        bh.consume(ANY_SQL)
        bh.consume(number)
    }

    @Benchmark
    fun anyGtFilter(bh: Blackhole) = bh.consume(T::children any (C::number gt number))

    @Benchmark
    fun anyGtStatement(bh: Blackhole) = bh.consume(any.toCommand())

    @Benchmark
    fun anyGtBuild(bh: Blackhole) = bh.consume(session.query<T>().where(T::children any (C::number gt number)).toCommand())

    // ---- a flat select projection ----

    @Benchmark
    fun selectFlatFloor(bh: Blackhole) = bh.consume(FLAT_SQL)

    @Benchmark
    fun selectFlatFilter(bh: Blackhole) {
        bh.consume(S::name from T::name)
        bh.consume(S::number from T::number)
    }

    @Benchmark
    fun selectFlatStatement(bh: Blackhole) = bh.consume(flat.toCommand())

    @Benchmark
    fun selectFlatBuild(bh: Blackhole) =
        bh.consume(session.query<T>().select(S::class.java, S::name from T::name, S::number from T::number).toCommand())

    internal companion object {
        // What the three queries write, as a hand-writer would have them in the source: checked in setup of the
        // round-trip benchmark against what the queries write.
        const val NESTED_SQL = "select d.data from bench_query_dsl.mt_doc_interopquerytarget as d where CAST(d.data -> 'inner' ->> 'number' as integer) > ?"
        const val ANY_SQL = "select d.data from bench_query_dsl.mt_doc_interopquerytarget as d where jsonb_path_exists(d.data, '$.children[*] ? (@.number > \$val1)', ?)"
        const val FLAT_SQL = "select  (jsonb_build_object('name', d.data ->> 'name') || jsonb_strip_nulls(jsonb_build_object('number', CAST(d.data ->> 'number' as integer))))  as data " +
            "from bench_query_dsl.mt_doc_interopquerytarget as d"
    }
}

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
open class QueryRoundTripBenchmark {
    private lateinit var bench: BenchStore
    private lateinit var session: QuerySession
    private lateinit var raw: Connection
    private var number = 5

    @Setup
    fun setup() {
        bench = BenchStore()
        session = bench.session
        raw = TestDataSource().connection
        // the floor runs the statements the queries write, or it is no floor
        check(statement(session.query<T>().where(T::inner / I::number gt number).toCommand().sql) == QueryBuildBenchmark.NESTED_SQL)
        check(statement(session.query<T>().where(T::children any (C::number gt number)).toCommand().sql) == QueryBuildBenchmark.ANY_SQL)
        check(statement(session.query<T>().select(S::class.java, S::name from T::name, S::number from T::number).toCommand().sql) == QueryBuildBenchmark.FLAT_SQL)
        check(nestedGtRawJdbc().size == nestedGtDsl().size && nestedGtDsl().size == 5)
        check(anyGtRawJdbc().size == anyGtDsl().size && anyGtDsl().isNotEmpty())
        check(selectFlatRawJdbc().size == selectFlatDsl().size && selectFlatDsl().size == 8)
    }

    private fun statement(sql: String) = sql.trim().removeSuffix(";")

    @TearDown
    fun tearDown() {
        raw.close()
        bench.close()
    }

    private fun <R> read(sql: String, parameter: Any?, type: Class<R>): List<R> {
        raw.prepareStatement(sql).use { ps ->
            if (parameter != null) ps.setObject(1, parameter)
            ps.executeQuery().use { rs ->
                val rows = ArrayList<R>()
                while (rs.next()) rows.add(bench.store.serializer.fromJson(rs.getString(1), type))
                return rows
            }
        }
    }

    @Benchmark
    fun nestedGtRawJdbc(): List<T> = read(QueryBuildBenchmark.NESTED_SQL, number, T::class.java)

    @Benchmark
    fun nestedGtDsl(): List<T> = session.query<T>().where(T::inner / I::number gt number).toList()

    @Benchmark
    fun anyGtRawJdbc(): List<T> =
        read(QueryBuildBenchmark.ANY_SQL, PGobject().apply { type = "jsonb"; value = "{\"val1\":$number}" }, T::class.java)

    @Benchmark
    fun anyGtDsl(): List<T> = session.query<T>().where(T::children any (C::number gt number)).toList()

    @Benchmark
    fun selectFlatRawJdbc(): List<S> = read(QueryBuildBenchmark.FLAT_SQL, null, S::class.java)

    @Benchmark
    fun selectFlatDsl(): List<S?> = session.query<T>().select(S::class.java, S::name from T::name, S::number from T::number).toList()
}
