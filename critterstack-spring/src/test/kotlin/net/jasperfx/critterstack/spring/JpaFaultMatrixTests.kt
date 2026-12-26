package net.jasperfx.critterstack.spring

import eu.rekawek.toxiproxy.model.ToxicDirection
import jakarta.persistence.EntityManager
import net.jasperfx.critterstack.spring.testing.FaultMatrix
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.PipelineOptions
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.function.Executable
import org.springframework.context.ApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * Issue #14: spike 2 Q2's nine faults through mode B under `JpaTransactionManager`, beside mode A on the same pool, on
 * the same harness ([FaultMatrix]); then the failures only JPA adds, those of Hibernate's flush, which
 * `JpaTransactionManager` runs inside `doCommit`. Each fault fires on attempt 1 only.
 */
@Tag("disruptive") // every scenario injects Toxiproxy toxics, shared across lanes
@TestMethodOrder(MethodOrderer.MethodName::class)
class JpaFaultMatrixTests {
    companion object {
        lateinit var jpa: ConfigurableApplicationContext
        lateinit var tiny: ConfigurableApplicationContext // pool of 1 for exhaustion
        lateinit var lazy: ConfigurableApplicationContext // pool auto-commit off: Hibernate takes its connection late
        lateinit var lazyTiny: ConfigurableApplicationContext
        lateinit var flushFirst: ConfigurableApplicationContext
        lateinit var direct: DataSource
        val entries = Entries()

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset(); Toxi.clear(); AppEntry.createTable()
            jpa = JpaCtx.start()
            tiny = JpaCtx.start(maxPool = 1, connectionTimeoutMs = 300)
            lazy = JpaCtx.start(poolAutoCommit = false)
            lazyTiny = JpaCtx.start(maxPool = 1, connectionTimeoutMs = 300, poolAutoCommit = false)
            flushFirst = JpaCtx.start(flushFirst = true)
            direct = Db.dataSource(maxPool = 4)
            // A store's first command checks its event storage on a connection of its own: spend that before the faults,
            // or an exhausted pool is met by the check and not by the transaction.
            for (ctx in listOf(jpa, tiny, lazy, lazyTiny, flushFirst)) FaultMatrix(ctx, ctx, direct).runOne(FaultMatrix.Fault("warm-up"), "A", withModulith = false)
        }

        @JvmStatic @AfterAll fun stop() {
            Toxi.clear()
            listOf(jpa, tiny, lazy, lazyTiny, flushFirst).forEach { it.close() }
            (direct as AutoCloseable).close()
        }
    }

    /**
     * The handler's own JPA write, through the harness's seam for work inside the transaction: it runs on every attempt
     * after the decision and before the store's append. Its "publications" are the rows it left for the stream.
     */
    class Entries : FaultMatrix.Modulith {
        var write: (EntityManager, UUID) -> Unit = ::insert
        var attempts = 0

        override fun sink(ctx: ApplicationContext): CommandPipeline.EventSink {
            val em = JpaCtx.entityManager(ctx)
            attempts = 0
            return CommandPipeline.EventSink { stream, _, _, _ -> attempts++; write(em, stream) }
        }

        override fun publications(stream: UUID): Long = Db.scalarLong("select count(*) from spring_jpa.app_entry where stream_id = ?", stream)
        override fun received(ctx: ApplicationContext, stream: UUID): Long = publications(stream)
    }

    private fun header(name: String, what: String) {
        Results.line(name, "| fault | $what | attempt-1 failure | attempt-1 outcome | attempts | result | deposits committed | entity rows committed |")
        Results.line(name, "|---|---|---|---|---|---|---|---|")
    }

    private fun line(name: String, mode: String, r: FaultMatrix.Row) =
        Results.line(name, "| ${r.fault} | $mode | ${r.firstFailure} | ${r.firstOutcome} | ${r.attempts} | ${r.result} | ${r.deposits} | ${r.publications ?: "–"} |")

    /** Counts the attempts a fault meets: the harness reports a command that failed in the end as one attempt. */
    private class Counted(private val fault: FaultMatrix.Fault) : FaultMatrix.Fault(fault.name, fault.iso, fault.tinyPool, fault.amount, fault.refuse) {
        var attempts = 0
        private var started = 0L
        var elapsedMs = 0L
        override fun before(stream: UUID, ds: DataSource) { attempts = 0; fault.before(stream, ds); started = System.nanoTime() }
        override fun onAcquire(attempt: Int) { attempts = attempt; fault.onAcquire(attempt) }
        override fun beforeAppend(attempt: Int, conn: Connection, stream: UUID) = fault.beforeAppend(attempt, conn, stream)
        override fun onCommit(attempt: Int) = fault.onCommit(attempt)
        override fun after() { elapsedMs = (System.nanoTime() - started) / 1_000_000; fault.after() }
    }

    private fun FaultMatrix.run(fault: FaultMatrix.Fault, mode: String, withEntity: Boolean = false): FaultMatrix.Row {
        val counted = Counted(fault)
        val row = runOne(counted, mode, withModulith = withEntity)
        lastElapsedMs = counted.elapsedMs
        return row.copy(attempts = maxOf(row.attempts, counted.attempts))
    }
    private var lastElapsedMs = 0L

    @Test
    fun q2_mode_b_under_jpa_beside_mode_a() {
        val name = "s2-jpa-q2"
        header(name, "mode")
        val plain = FaultMatrix(jpa, tiny, direct)
        val writing = FaultMatrix(jpa, tiny, direct, entries)
        val late = FaultMatrix(lazy, lazyTiny, direct)
        entries.write = ::insert
        val failures = ArrayList<Executable>()
        val waits = ArrayList<String>()
        for (i in plain.faults.indices) {
            val fault = plain.faults[i]
            val a = plain.run(fault, "A")
            line(name, "A", a)
            /** [row] is mode A's in outcome, attempts, result and rows, but for what [but] changes. */
            fun check(mode: String, row: FaultMatrix.Row, but: (Expected) -> Expected = { it }) {
                line(name, mode, row)
                val expected = but(Expected(a.firstOutcome, a.attempts, a.deposits))
                failures.add { expected.assertMatches(row, mode) }
                // Atomic: the entity is there exactly when the events are.
                row.publications?.let { failures.add { assertEquals(row.deposits, it, "$mode: $row") } }
            }

            check("B, JPA", plain.run(fault, "B"))
            // With an entity to flush, the last fault's toxic is there before the flush: the response it loses is the
            // flush's, and nothing is committed. The lost COMMIT itself is in the flush table.
            check("B, JPA, the handler persists an entity", writing.run(writing.faults[i], "B", withEntity = true)) {
                if (fault.name.startsWith("commit response lost")) it.copy(committed = 0) else it
            }
            // Hibernate takes no connection at begin when the pool's auto-commit is off: an exhausted pool is met by
            // the first statement, in the Execute phase.
            check("B, JPA, pool auto-commit off", late.run(late.faults[i], "B")) {
                if (fault.name == "pool exhaustion") it.copy(outcome = "DiedUncommitted") else it
            }
            // The request's EntityManager keeps its connection, dead or not, until it is closed: every re-run gets the
            // dead one, up to the pipeline's maxAttempts.
            val open = JpaCtx.withOpenEntityManager(if (fault.tinyPool) tiny else jpa) { plain.run(fault, "B") }
            check("B, JPA, open-in-view", open) {
                if (a.firstOutcome == "DiedUncommitted") it.copy(attempts = PipelineOptions.DEFAULTS.maxAttempts, committed = 0) else it
            }
            if (open.attempts > 2) waits.add("$lastElapsedMs ms (${fault.name})")
        }
        Results.line(name, "\nHow long the caller waited for the ${PipelineOptions.DEFAULTS.maxAttempts} attempts on the dead connection, open-in-view: ${waits.joinToString()}.")
        assertAll(failures)
    }

    /** One failure of the flush, and what the handler writes to cause it. */
    private class FlushFault(val fault: FaultMatrix.Fault, val expected: Expected, val remedied: Expected = expected, val write: (EntityManager, UUID) -> Unit)

    /** What attempt 1 is classified as, how many attempts were made, and how many commands were committed. */
    private data class Expected(val outcome: String, val attempts: Int, val committed: Long) {
        /** [row] is this, and the caller was told of a failure when nothing was committed or nobody knows. */
        fun assertMatches(row: FaultMatrix.Row, where: String) {
            assertEquals(this, Expected(row.firstOutcome, row.attempts, row.deposits), "$where: $row")
            assertEquals(committed == 0L || outcome == "Unknown", row.result.startsWith("failed"), "$where: $row")
        }
    }

    /** Where the flush runs. The last two are the remedies the findings compare. */
    private enum class FlushAt(val text: String) {
        Commit("as shipped: in `doCommit`"),
        Handler("the handler calls `em.flush()`"),
        BeforeCommit("`status.flush()` right before the commit"),
    }

    private fun flushFaults(at: FlushAt): List<FlushFault> {
        // The harness makes up the stream's id, so a row seeded before the command carries it and is found by it.
        fun code(stream: UUID) = "code-$stream"
        fun seed(stream: UUID, conn: Connection? = null) {
            val sql = "insert into spring_jpa.app_entry (id, stream_id, code, touched, version) values (?, ?, ?, 0, 0)"
            if (conn == null) Db.exec(sql, stream, UUID(0, 0), code(stream)) else Db.execOn(conn, sql, stream, UUID(0, 0), code(stream))
        }
        fun touchFromOutside(stream: UUID) = Db.exec("update spring_jpa.app_entry set touched = touched + 10, version = version + 1 where id = ?", stream)
        fun flush(em: EntityManager) { if (at == FlushAt.Handler) em.flush() }
        val insertSameCode = { em: EntityManager, stream: UUID ->
            em.persist(AppEntry(UUID.randomUUID(), stream, code(stream)))
            flush(em)
        }
        /** Change the seeded row; [first] runs on attempt 1 once it is read, before it is changed and flushed. */
        fun update(first: (EntityManager, UUID) -> Unit) = { em: EntityManager, stream: UUID ->
            val entry = em.find(AppEntry::class.java, stream)
            if (entries.attempts == 1) first(em, stream)
            entry.streamId = stream
            entry.touched += 1
            flush(em)
        }

        open class Seeded(name: String, iso: Int = Connection.TRANSACTION_READ_COMMITTED) : FaultMatrix.Fault(name, iso) {
            override fun before(stream: UUID, ds: DataSource) = seed(stream)
            override fun onAcquire(attempt: Int) { if (attempt == 2) Toxi.clear() }
            override fun after() { AppEntry.beforeUpdate.set(null); AppEntry.afterUpdate.set(null); super.after() }
        }
        val died = Expected("Unknown", 1, 0) // nothing was committed, but the phase says Commit
        val diedBefore = Expected("DiedUncommitted", 2, 1) // the same failure while the phase says Execute
        return listOf(
            FlushFault(FaultMatrix.Fault("none"), Expected("–", 1, 1)) { em, stream -> insert(em, stream); flush(em) },
            FlushFault(Seeded("unique violation in the flush (23505)"), Expected("Deterministic", 1, 0), write = insertSameCode),
            FlushFault(object : FaultMatrix.Fault("lock timeout in the flush (55P03)") {
                var lock: Connection? = null
                override fun before(stream: UUID, ds: DataSource) { lock = Db.connect().also { it.autoCommit = false; seed(stream, it) } }
                override fun onAcquire(attempt: Int) { if (attempt == 2) release() }
                fun release() { lock?.let { if (!it.isClosed) { it.rollback(); it.close() } } }
                override fun after() { release(); super.after() }
            }, Expected("RolledBack", 2, 1), write = insertSameCode),
            FlushFault(Seeded("serialization failure in the flush, at Serializable (40001)", Connection.TRANSACTION_SERIALIZABLE),
                Expected("Conflict", 2, 1), write = update { _, stream -> touchFromOutside(stream) }),
            FlushFault(Seeded("stale `@Version` in the flush, at ReadCommitted (0 rows updated)"),
                Expected("Deterministic", 1, 0), write = update { _, stream -> touchFromOutside(stream) }),
            FlushFault(Seeded("connection cut in the flush (reset_peer)"), died, diedBefore, update { _, _ ->
                AppEntry.beforeUpdate.set { Toxi.proxy.toxics().resetPeer("reset", ToxicDirection.UPSTREAM, 0) }
            }),
            FlushFault(Seeded("backend killed in the flush (57P01)"), died, diedBefore, update { em, _ ->
                val pid = (em.createNativeQuery("select pg_backend_pid()").singleResult as Number).toInt()
                AppEntry.beforeUpdate.set { Db.exec("select pg_terminate_backend(?)", pid); Thread.sleep(100) }
            }),
            FlushFault(Seeded("flush response lost (timeout toxic)"), died, diedBefore, update { _, _ ->
                AppEntry.beforeUpdate.set { Toxi.timeout(ToxicDirection.DOWNSTREAM) }
            }),
            // The toxic goes in once the flush is answered. When the handler flushed, the append is still to come, so
            // there it goes in where the harness's own commit fault does.
            FlushFault(object : Seeded("commit response lost, after the flush (timeout toxic)") {
                override fun onCommit(attempt: Int) { if (attempt == 1 && at == FlushAt.Handler) Toxi.timeout(ToxicDirection.DOWNSTREAM) }
            }, Expected("Unknown", 1, 1), write = update { _, _ ->
                if (at != FlushAt.Handler) AppEntry.afterUpdate.set { Toxi.timeout(ToxicDirection.DOWNSTREAM) }
            }),
        )
    }

    @Test
    fun q2_flush_failures_as_shipped_and_with_the_flush_moved_before_the_commit_phase() {
        val name = "s2-jpa-flush"
        header(name, "where the flush runs")
        val failures = ArrayList<Executable>()
        for (at in FlushAt.entries) {
            val ctx = if (at == FlushAt.BeforeCommit) flushFirst else jpa
            val matrix = FaultMatrix(ctx, ctx, direct, entries)
            for (f in flushFaults(at)) {
                entries.write = f.write
                val row = matrix.runOne(f.fault, "B", withModulith = true)
                val r = row.copy(attempts = maxOf(row.attempts, entries.attempts)) // the harness counts a failed command as one attempt
                line(name, at.text, r)
                val expected = if (at == FlushAt.Commit) f.expected else f.remedied
                failures.add { expected.assertMatches(r, at.text) }
                failures.add { assertEquals(r.deposits, r.publications, "events and entity disagree: ${at.text}: $r") }
            }
        }
        assertAll(failures)
    }
}

private fun insert(em: EntityManager, stream: UUID) = em.persist(AppEntry(UUID.randomUUID(), stream, "code-${UUID.randomUUID()}"))
