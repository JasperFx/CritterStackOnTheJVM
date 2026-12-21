package marten.spike

import marten.spike.support.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.util.UUID

/** Step 2: execution and per-statement result dispatch (Q1, Q2; baseline statements 5-8, 24). */
class ExecutionTests {
    companion object {
        @JvmStatic @BeforeAll fun schema() { Db.resetSchema(); Toxi.clear() }
    }

    @AfterEach fun clearToxics() = Toxi.clear()

    private fun count(table: String) = Db.scalarLong("select count(*) from $table")

    @Test
    fun q1_the_marten_shaped_commit_is_one_composite_with_one_sync() {
        val uow = UnitOfWork(cache = CompositeCache())
        val stream = UUID.randomUUID()
        val append = Fixtures.commitShape(uow, stream)
        uow.build()
        assertEquals(1, uow.pages.size)
        val page = uow.pages[0]
        assertEquals(4, page.statementCount)
        Results.line("q1", "Commit shape SQL (${page.statementCount} statements, ${page.builder.totalParameterCount} parameters):\n\n```sql\n${page.sql.replace(";", ";\n")}\n```")

        val exec = BatchExecutor(Db.dataSource())
        Db.connect().use { c ->
            c.autoCommit = false
            WireCounter().use { w ->
                exec.executePage(c, page, uow.failures)
                Results.line("q1", "execute(): Sync=${w.syncs} Parse=${w.parses} Bind=${w.binds} Execute=${w.executes}")
                assertEquals(1, w.syncs.get(), w.lines.joinToString("\n"))
                assertEquals(4, w.executes.get())
                w.reset()
                c.commit()
                Results.line("q1", "commit(): Sync=${w.syncs}")
                assertEquals(1, w.syncs.get())
            }
        }
        assertTrue(uow.failures.isEmpty(), uow.failures.toString())
        assertEquals(listOf(1L, 2L, 3L), append.versions.take(3))
        assertTrue(append.sequences[0] > 0 && append.sequences[1] == append.sequences[0] + 1)
        assertEquals(3, Db.scalarLong("select version from mt_streams where id = '$stream'"))
    }

    @Test
    fun q1_one_round_trip_under_injected_latency() {
        // Composite vs N separate executes, on a warm connection through Toxiproxy. Latency is DOWNSTREAM only, so one
        // round trip costs ~L.
        Results.line("q1-latency", "| latency | composite execute (4 stmts) | 4 separate executes | commit | Sync per composite |")
        Results.line("q1-latency", "|---|---|---|---|---|")
        for (latency in listOf(0L, 1L, 20L)) {
            Db.connect(proxied = true).use { c ->
                c.autoCommit = false
                val exec = BatchExecutor(Db.dataSource())
                fun buildPage(): Pair<UnitOfWork, OperationPage> {
                    val u = UnitOfWork(cache = CompositeCache()); Fixtures.commitShape(u); u.build(); return u to u.pages[0]
                }
                repeat(3) { val (u, p) = buildPage(); exec.executePage(c, p, u.failures); c.commit() } // warm
                Toxi.latency(latency)
                val samples = 5
                var composite = 0L; var separate = 0L; var commit = 0L; var syncs = 0
                repeat(samples) {
                    val (u, p) = buildPage()
                    val w = WireCounter()
                    val t0 = System.nanoTime()
                    exec.executePage(c, p, u.failures)
                    composite += System.nanoTime() - t0
                    syncs = w.syncs.get(); w.close()
                    val t1 = System.nanoTime(); c.commit(); commit += System.nanoTime() - t1
                    assertTrue(u.failures.isEmpty())
                    // The same four statements, one execute each.
                    val (u2, p2) = buildPage()
                    val parts = p2.sql.split(';')
                    var bindIndex = 0
                    val t2 = System.nanoTime()
                    for (part in parts) {
                        c.prepareStatement(part).use { ps ->
                            val n = part.count { it == '?' }
                            for (k in 1..n) ps.setObject(k, p2.builder.parameterValue(bindIndex++))
                            ps.execute()
                        }
                    }
                    separate += System.nanoTime() - t2
                    c.commit()
                }
                Toxi.clear()
                val ms = { ns: Long -> "%.1f ms".format(ns / samples / 1e6) }
                Results.line("q1-latency", "| $latency ms | ${ms(composite)} | ${ms(separate)} | ${ms(commit)} | $syncs |")
                if (latency == 20L) {
                    assertTrue(composite / samples < 35_000_000, "composite took ${ms(composite)} at 20 ms")
                    assertTrue(separate / samples > 75_000_000, "separate took ${ms(separate)} at 20 ms")
                }
            }
        }
    }

    @Test
    fun q1_the_deadlock_guard_adds_round_trips_past_about_255_statements() {
        // pgJDBC forces a Sync (a full round trip) once its response estimate passes MAX_BUFFERED_RECV_BYTES = 64,000,
        // a hard-coded constant; an undescribed statement is estimated at 250 bytes. So "one round trip" holds for a
        // page of at most ~255 statements, and Marten's 500-operation page costs two.
        Results.line("q1-guard", "| statements in the composite | Syncs | execute at 20 ms latency |")
        Results.line("q1-guard", "|---|---|---|")
        Db.connect(proxied = true).use { c ->
            c.autoCommit = false
            for (n in listOf(100, 255, 256, 300, 500, 1000)) {
                val u = UnitOfWork()
                repeat(n) { u.add(UpsertDocument("mt_doc_target", UUID.randomUUID(), "{}", UUID.randomUUID())) }
                u.build()
                Toxi.latency(20)
                val w = WireCounter()
                val t0 = System.nanoTime()
                BatchExecutor(Db.dataSource()).executePage(c, u.pages[0], u.failures)
                val ms = (System.nanoTime() - t0) / 1e6
                w.close(); Toxi.clear(); c.rollback()
                Results.line("q1-guard", "| $n | ${w.syncs} | ${"%.0f".format(ms)} ms |")
                if (n <= 255) assertEquals(1, w.syncs.get())
                if (n >= 300) assertTrue(w.syncs.get() >= 2)
            }
        }
    }

    @Test
    fun statement_5_paging_by_operation_count_one_transaction_and_a_late_failure_rolls_back_every_page() {
        val ds = Db.dataSource()
        val exec = BatchExecutor(ds)
        val before = count("mt_doc_target")
        val uow = UnitOfWork()
        repeat(1200) { uow.add(UpsertDocument("mt_doc_target", UUID.randomUUID(), Fixtures.json(it), UUID.randomUUID())) }
        uow.build()
        assertEquals(listOf(500, 500, 200), uow.pages.map { it.operationCount })
        exec.execute(uow)
        assertEquals(before + 1200, count("mt_doc_target"))

        // Page 3 fails: pages 1 and 2 roll back with it.
        val bad = UnitOfWork()
        repeat(1100) { bad.add(UpsertDocument("mt_doc_target", UUID.randomUUID(), Fixtures.json(it), UUID.randomUUID())) }
        bad.add(RawStatement("insert into no_such_table values (1)"))
        assertThrows(CommandException::class.java) { exec.execute(bad) }
        assertEquals(before + 1200, count("mt_doc_target"))
        assertEquals(1, exec.lastAttempts)
    }

    /** An operation binding [n] parameters, to exercise the composite-total cap. */
    class WideSelect(private val n: Int) : StorageOperation {
        override val returnsRows get() = true
        override fun configureCommand(builder: CommandBuilder) {
            builder.append("select ")
            for (i in 0 until n) { if (i > 0) builder.append('+'); builder.appendParameter(1); builder.append("::int") }
        }
    }

    @Test
    fun pgjdbc_caps_parameters_on_the_composite_total_so_pages_split_by_parameter_count() {
        // 300 operations x 250 parameters = 75,000: every statement is far under 65,535, the composite is not.
        val unpaged = UnitOfWork(PagingOptions(maxParameters = Int.MAX_VALUE))
        repeat(300) { unpaged.add(WideSelect(250)) }
        unpaged.build()
        assertEquals(1, unpaged.pages.size)
        val e = assertThrows(PSQLException::class.java) {
            Db.connect().use { c -> c.prepareStatement(unpaged.pages[0].sql) }
        }
        Results.line("q1", "One composite with 75,000 total parameters (250 per statement): `${e.sqlState}` ${e.message}")

        val paged = UnitOfWork() // default cap 60,000
        repeat(300) { paged.add(WideSelect(250)) }
        paged.build()
        assertEquals(listOf(240, 60), paged.pages.map { it.operationCount })
        BatchExecutor(Db.dataSource()).execute(paged)
    }

    @Test
    fun statement_7_domain_failures_one_is_rethrown_several_are_aggregated_and_nothing_commits() {
        val exec = BatchExecutor(Db.dataSource())
        val id1 = UUID.randomUUID(); val id2 = UUID.randomUUID(); val v = UUID.randomUUID()
        exec.execute(UnitOfWork().add(UpsertDocument("mt_doc_target", id1, "{}", v)).add(UpsertDocument("mt_doc_target", id2, "{}", v)))
        val before = count("mt_doc_target")

        val one = UnitOfWork().add(UpsertDocument("mt_doc_target", UUID.randomUUID(), "{}", v))
            .add(OptimisticUpdate("mt_doc_target", id1, """{"x":1}""", UUID.randomUUID(), UUID.randomUUID()))
        assertThrows(ConcurrencyException::class.java) { exec.execute(one) }
        assertEquals(before, count("mt_doc_target"))

        val two = UnitOfWork().add(OptimisticUpdate("mt_doc_target", id1, "{}", UUID.randomUUID(), UUID.randomUUID()))
            .add(UpsertDocument("mt_doc_target", UUID.randomUUID(), "{}", v))
            .add(OptimisticUpdate("mt_doc_target", id2, "{}", UUID.randomUUID(), UUID.randomUUID()))
        val agg = assertThrows(AggregateFailureException::class.java) { exec.execute(two) }
        assertEquals(2, agg.failures.size)
        assertTrue(agg.failures.all { it is ConcurrencyException })
        assertEquals(before, count("mt_doc_target"))
        assertEquals(1, exec.lastAttempts) // domain failures are deterministic
    }

    @Test
    fun statement_8_each_operation_sees_its_own_affected_row_count_never_a_cumulative_one() {
        // #5502: Npgsql's DbDataReader.RecordsAffected is cumulative; JDBC's getUpdateCount is per statement.
        Db.exec("drop table if exists counts; create table counts (id int, g int); insert into counts select i, i % 3 from generate_series(1, 9) i")
        val a = RawStatement("update counts set g = g where g = 0")
        val b = RawStatement("update counts set g = g where g = 99")
        val c = RawStatement("update counts set g = g where g in (1, 2)")
        val sel = RawStatement("select * from counts", expectRows = true)
        BatchExecutor(Db.dataSource()).execute(UnitOfWork().add(a).add(b).add(sel).add(c))
        assertEquals(3, a.lastUpdateCount); assertEquals(0, b.lastUpdateCount); assertEquals(6, c.lastUpdateCount)
        assertEquals(-1, sel.lastUpdateCount); assertEquals(9, sel.rowsSeen)
    }

    @Test
    fun an_operation_writing_two_statements_gets_both_results_in_order() {
        class Two : StorageOperation {
            val seen = ArrayList<String>()
            override fun configureCommand(builder: CommandBuilder) { builder.append("select 1"); builder.startNewCommand(); builder.append("select 2, 3") }
            override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
                val rs = result.resultSet!!; rs.next(); seen.add("${result.statementIndex}/${result.localIndex}:${rs.getInt(1)}")
            }
        }
        val first = RawStatement("select 0", expectRows = true)
        val two = Two(); val last = RawStatement("select 9", expectRows = true)
        BatchExecutor(Db.dataSource()).execute(UnitOfWork().add(first).add(two).add(last))
        assertEquals(listOf("1/0:1", "2/1:2"), two.seen)
        assertEquals(1, last.rowsSeen)
    }

    // ---------------- batched reads (statement 24) ----------------

    @Test
    fun statement_24_three_queries_one_round_trip_in_order() {
        val exec = BatchExecutor(Db.dataSource())
        val id = UUID.randomUUID(); val stream = UUID.randomUUID()
        val uow = UnitOfWork().add(UpsertDocument("mt_doc_user", id, """{"n":1}""", UUID.randomUUID()))
        uow.add(Fixtures.quickAppend(uow, stream, 2, null))
        exec.execute(uow)

        val q = BatchedQuery(Db.dataSource())
        val doc = q.add(LoadJson("mt_doc_user", id))
        val version = q.add(StreamVersion(stream))
        val pair = q.add(TwoStatementHandler("select 7", "select 8"))
        WireCounter().use { w ->
            q.execute()
            Results.line("q1", "Batched read of 3 handlers (4 statements): Sync=${w.syncs} (includes Hikari's isValid probe if the connection was idle)")
        }
        assertEquals("""{"n": 1}""", doc.get()); assertEquals(2L, version.get()); assertEquals(7L to 8L, pair.get())
    }

    @Test
    fun statement_24_a_missing_result_set_is_an_error_and_every_unread_item_fails() {
        class Lies : QueryHandler<Long> {
            override val statementCount get() = 2 // writes one, claims two
            override fun configureCommand(builder: CommandBuilder) { builder.append("select 1") }
            override fun handle(rs: java.sql.ResultSet, index: Int): Long? { rs.next(); return rs.getLong(1) }
        }
        val q = BatchedQuery(Db.dataSource())
        val a = q.add(CountRows("mt_streams"))
        val b = q.add(CountRows("mt_events"))
        val c = q.add(Lies())
        val e = assertThrows(IllegalStateException::class.java) { q.execute() }
        assertEquals("There is no next result to read over.", e.message)
        assertFalse(a.isCompletedExceptionally); assertFalse(b.isCompletedExceptionally) // read before the failure
        assertTrue(c.isCompletedExceptionally)
    }

    @Test
    fun statement_24_6034_a_failed_execute_completes_every_item_exceptionally() {
        val q = BatchedQuery(Db.dataSource(), RetryPolicy(baseDelayMs = 0))
        val a = q.add(CountRows("mt_streams"))
        val b = q.add(CountRows("no_such_table"))
        val c = q.add(CountRows("mt_events"))
        assertThrows(PSQLException::class.java) { q.execute() }
        assertTrue(listOf(a, b, c).all { it.isCompletedExceptionally })
        assertEquals(4, q.lastAttempts) // Marten parity: a deterministic 42P01 is still retried on reads
    }

    // ---------------- Q2: attribution of a mid-composite failure ----------------

    private fun failingUow(position: String, kind: String): Triple<UnitOfWork, Int, String> {
        val existing = UUID.randomUUID()
        BatchExecutor(Db.dataSource()).execute(UnitOfWork().add(InsertUser(existing, "{}", UUID.randomUUID(), null, null)))
        val stream = UUID.randomUUID()
        BatchExecutor(Db.dataSource()).execute(UnitOfWork().also { it.add(Fixtures.quickAppend(it, stream, 1, null)) })
        val uow = UnitOfWork()
        val failing: StorageOperation = when (kind) {
            "unique violation" -> InsertUser(existing, "{}", UUID.randomUUID(), null, null)
            "check violation" -> InsertUser(UUID.randomUUID(), "{}", UUID.randomUUID(), null, -1)
            "function raising (MT003)" -> Fixtures.quickAppend(uow, stream, 2, expected = 99)
            else -> error(kind)
        }
        val fillers = listOf<StorageOperation>(
            UpsertDocument("mt_doc_target", UUID.randomUUID(), "{}", UUID.randomUUID()),
            InsertUser(UUID.randomUUID(), "{}", UUID.randomUUID(), null, null), // same table as two of the failures
            Fixtures.quickAppend(uow, UUID.randomUUID(), 1, null),              // same function as the third
        )
        val ops = when (position) {
            "first" -> listOf(failing) + fillers
            "middle" -> listOf(fillers[0], failing, fillers[1], fillers[2])
            else -> fillers + failing
        }
        ops.forEach { uow.add(it) }
        uow.build()
        return Triple(uow, ops.indexOf(failing), uow.pages[0].sql)
    }

    @Test
    fun q2_what_pgjdbc_gives_back_for_a_failure_mid_composite() {
        Results.line("q2", "| failing statement | failure | SQLSTATE | table | constraint | routine / where | public API: table/constraint/routine | public API + key value in detail/message | internal API (counting ResultHandler) |")
        Results.line("q2", "|---|---|---|---|---|---|---|---|---|")
        var publicOk = 0; var internalOk = 0; var total = 0; var valueOk = 0
        for (kind in listOf("unique violation", "check violation", "function raising (MT003)")) {
            for (position in listOf("first", "middle", "last")) {
                val (uow, expected, _) = failingUow(position, kind)
                val page = uow.pages[0]
                val raw = Db.connect().use { c ->
                    c.autoCommit = false
                    val ex = runCatching { c.prepareStatement(page.sql).use { ps -> page.builder.bind(ps); ps.execute() } }.exceptionOrNull() as PSQLException
                    c.rollback(); ex
                }
                val sem = raw.serverErrorMessage!!
                val attributed = Attribution.statementIndexOf(page, raw, useValues = false)
                val byValue = Attribution.statementIndexOf(page, raw, useValues = true)
                if (byValue == expected) valueOk++
                val internal = InternalApiAttribution.failingStatementIndex(page) { Db.connect() }
                total++
                if (attributed == expected) publicOk++
                if (internal == expected) internalOk++
                Results.line("q2", "| $position ($expected) | $kind | ${raw.sqlState} | ${sem.table} | ${sem.constraint} | ${sem.routine} / ${sem.where?.replace("\n", " ")} | ${if (attributed < 0) "ambiguous" else attributed.toString()}${if (attributed == expected) " ✓" else " ✗"} | ${if (byValue < 0) "ambiguous" else byValue.toString()}${if (byValue == expected) " ✓" else " ✗"} | $internal${if (internal == expected) " ✓" else " ✗"} |")
                assertEquals(expected, internal)
            }
        }
        Results.line("q2", "\nPublic API by table/constraint/routine attributed $publicOk/$total (every case has a sibling on the same table or function, the normal Marten shape); adding the key value PostgreSQL echoes in DETAIL (23505 `Key (id)=(...)`, 23514 `Failing row contains (...)`) or the stream id in the MT003 message attributed $valueOk/$total; the internal QueryExecutor + counting ResultHandler attributed $internalOk/$total.")
    }

    @Test
    fun q2_the_executor_translates_through_the_attributed_operation_only() {
        // Two InsertUser on mt_doc_user: the table is ambiguous, the key value in DETAIL is not, so the failing
        // operation's own transform runs.
        val (uow, _, _) = failingUow("middle", "unique violation")
        assertThrows(DocumentAlreadyExistsException::class.java) { BatchExecutor(Db.dataSource()).execute(uow) }

        // When neither the table nor a value identifies one operation, the failure is offered to NO operation and
        // surfaces as the built-in CommandException with statementIndex -1 (Marten #5914's rule).
        val bad = UnitOfWork()
            .add(RawStatement("insert into mt_events(seq_id, id, stream_id, version, data, type) values (-1, gen_random_uuid(), gen_random_uuid(), 1, '{}', 'x')", tag = "mt_events"))
            .add(RawStatement("insert into mt_events(seq_id, id, stream_id, version, data, type) values (-2, gen_random_uuid(), gen_random_uuid(), 1, '{}', 'x')", tag = "mt_events"))
        val e = assertThrows(CommandException::class.java) { BatchExecutor(Db.dataSource()).execute(bad) }
        assertEquals(-1, e.statementIndex)
        assertEquals("23503", (e.cause as PSQLException).sqlState)
    }
}
