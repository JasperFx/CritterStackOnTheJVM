package net.jasperfx.critterstack.spring

import net.jasperfx.weasel.*

import eu.rekawek.toxiproxy.model.ToxicDirection
import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.postgresql.PGConnection
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * Spike 2 Q2 + Q4: spike 1's fault injections through mode A (owned), mode B (pipeline-started Spring transaction)
 * and mode C (joined), with Modulith's JDBC registry on for B and C. Each fault fires on attempt 1 only.
 */
@Tag("disruptive") // every scenario injects Toxiproxy toxics, shared across lanes
@TestMethodOrder(MethodOrderer.MethodName::class)
class FaultMatrixTests {
    companion object {
        lateinit var main: ConfigurableApplicationContext
        lateinit var tiny: ConfigurableApplicationContext // pool of 1 for exhaustion
        lateinit var direct: DataSource
        val rows = ArrayList<Row>()

        @JvmStatic @BeforeAll fun start() {
            Db.resetSchema(); Toxi.clear()
            main = SpringCtx.start()
            tiny = SpringCtx.start(maxPool = 1, connectionTimeoutMs = 300, extra = mapOf("spring.modulith.events.jdbc.schema-initialization.enabled" to false))
            direct = Db.dataSource(maxPool = 4)
        }

        @JvmStatic @AfterAll fun stop() {
            Toxi.clear(); main.close(); tiny.close(); (direct as AutoCloseable).close()
            Results.line("s2-q2q4", "| fault | mode | attempt-1 failure | attempt-1 outcome | attempts | result | deposits committed | publication rows | listener received |")
            Results.line("s2-q2q4", "|---|---|---|---|---|---|---|---|---|")
            for (r in rows) Results.line("s2-q2q4", "| ${r.fault} | ${r.mode} | ${r.firstFailure} | ${r.firstOutcome} | ${r.attempts} | ${r.result} | ${r.deposits} | ${r.publications} | ${r.received} |")
        }
    }

    data class Row(val fault: String, val mode: String, val firstFailure: String, val firstOutcome: String, val attempts: Int,
                   val result: String, val deposits: Long, val publications: Long, val received: Long)

    /** Fault hooks. Every hook gets the attempt number; faults fire on attempt 1. */
    open class Fault(val name: String, val iso: Int = Connection.TRANSACTION_READ_COMMITTED, val tinyPool: Boolean = false,
                     val amount: Long = 7, val refuse: Boolean = false) {
        open fun before(stream: UUID, ds: DataSource) {}
        open fun onAcquire(attempt: Int) {}
        open fun beforeAppend(attempt: Int, conn: Connection, stream: UUID) {}
        open fun onCommit(attempt: Int) {}
        open fun after() { Toxi.clear() }
    }

    private val faults: List<Fault> = listOf(
        Fault("none"),
        Fault("domain refusal (decide throws)", refuse = true),
        object : Fault("pool exhaustion", tinyPool = true) {
            var holder: java.util.concurrent.ScheduledExecutorService? = null
            override fun before(stream: UUID, ds: DataSource) {
                val held = ds.connection
                holder = Executors.newSingleThreadScheduledExecutor().also { it.schedule({ held.close() }, 450, TimeUnit.MILLISECONDS) }
            }
            override fun after() { holder?.shutdown(); holder?.awaitTermination(2, TimeUnit.SECONDS); super.after() }
        },
        object : Fault("connection cut before commit (reset_peer)") {
            override fun beforeAppend(attempt: Int, conn: Connection, stream: UUID) { if (attempt == 1) Toxi.proxy.toxics().resetPeer("reset", ToxicDirection.UPSTREAM, 0) }
            override fun onAcquire(attempt: Int) { if (attempt == 2) Toxi.clear() }
        },
        object : Fault("backend killed before commit (57P01)") {
            override fun beforeAppend(attempt: Int, conn: Connection, stream: UUID) {
                if (attempt == 1) { Db.exec("select pg_terminate_backend(?)", conn.unwrap(PGConnection::class.java).backendPID); Thread.sleep(100) }
            }
        },
        object : Fault("lock timeout (55P03)") {
            var lock: Connection? = null
            override fun before(stream: UUID, ds: DataSource) {
                lock = Db.connect().also { it.autoCommit = false; Db.execOn(it, "select * from mt_doc_target where id = ? for update", stream) }
            }
            override fun onAcquire(attempt: Int) { if (attempt == 2) release() }
            fun release() { lock?.let { if (!it.isClosed) { it.rollback(); it.close() } } }
            override fun after() { release(); super.after() }
        },
        object : Fault("version conflict at ReadCommitted (MT003)") {
            override fun beforeAppend(attempt: Int, conn: Connection, stream: UUID) { if (attempt == 1) CommandPipeline(direct).handle(Accounts, Accounts.Deposit(stream, 1000)) }
        },
        object : Fault("serialization failure at Serializable (40001)", iso = Connection.TRANSACTION_SERIALIZABLE) {
            override fun beforeAppend(attempt: Int, conn: Connection, stream: UUID) { if (attempt == 1) CommandPipeline(direct).handle(Accounts, Accounts.Deposit(stream, 1000)) }
        },
        object : Fault("commit response lost (timeout toxic)") {
            override fun onCommit(attempt: Int) { if (attempt == 1) Toxi.timeout(ToxicDirection.DOWNSTREAM) }
        },
    )

    private fun runOne(fault: Fault, mode: String, modulith: Boolean): Row {
        val ctx = if (fault.tinyPool) tiny else main
        val ds = ctx.getBean(DataSource::class.java)
        val stream = UUID.randomUUID()
        CommandPipeline(direct).handle(Accounts, Accounts.Open(stream))
        val p = CommandPipeline(ds, PipelineOptions.builder().isolation(fault.iso).build())
        var firstFailure = "–"; var firstOutcome = "–"
        // The fault hooks and the failure record, through the StoreObserver (#10). Mode C reports no Acquire or Commit
        // phase (the caller owns both), as before; its commit fault is a Spring synchronization below.
        p.observer = object : StoreObserver {
            override fun phaseStarted(phase: Phase, attempt: Int) {
                when (phase) { Phase.Acquire -> fault.onAcquire(attempt); Phase.Commit -> fault.onCommit(attempt); else -> {} }
            }
            override fun attemptFailed(kind: CommandKind, attempt: Int, outcome: Outcome, failure: Throwable) {
                if (attempt == 1) { firstFailure = chain(failure); firstOutcome = outcome.name }
            }
        }
        p.beforeAppend = CommandPipeline.AttemptHook { attempt, conn ->
            if (mode == "C" && attempt == 1) TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun beforeCommit(readOnly: Boolean) = fault.onCommit(1)
            })
            fault.beforeAppend(attempt, conn, stream)
        }
        if (modulith) p.eventSink = SpringEventSink(ctx)
        when (mode) {
            "A" -> {}
            "B" -> p.transactions = SpringStartedTransactions(ctx.getBean(PlatformTransactionManager::class.java), ds, fault.iso)
            "C" -> p.transactions = JoinedTransactions(ds)
        }
        val command: Accounts.Command = if (fault.refuse) Accounts.Withdraw(stream, 1_000_000) else Accounts.Deposit(stream, fault.amount)
        fault.before(stream, ds)
        var attempts = 1
        val result = try {
            val r = if (mode == "C") {
                val svc = ctx.getBean(JoinedService::class.java)
                svc.pipeline = p
                if (fault.iso == Connection.TRANSACTION_SERIALIZABLE) svc.depositSerializable(stream, fault.amount)
                else if (fault.refuse) svc.inTransaction { p.handle(Accounts, command) } else svc.deposit(stream, fault.amount)
            } else p.handle(Accounts, command)
            attempts = r.attempts
            "committed"
        } catch (e: Throwable) {
            "failed: ${e.javaClass.simpleName}"
        } finally {
            fault.after()
        }
        if (firstOutcome != "–" && result == "committed") attempts = maxOf(attempts, 2)
        Thread.sleep(300)
        val deposits = Db.scalarLong("select count(*) from mt_events where stream_id = ? and type = 'deposited' and (data->>'amount')::bigint = ?", stream, fault.amount)
        val pubs = Db.scalarLong("select count(*) from event_publication where serialized_event like ?", "%$stream%")
        val rec = ctx.getBean(Recorder::class.java)
        val deadline = System.currentTimeMillis() + 1500
        while (rec.received.count { it.stream == stream } < deposits && System.currentTimeMillis() < deadline) Thread.sleep(25)
        val received = rec.received.count { it.stream == stream }.toLong()
        return Row(fault.name, mode + if (modulith) " + Modulith" else "", firstFailure, firstOutcome, attempts, result, deposits, pubs, received)
    }

    private fun chain(e: Throwable): String {
        val parts = ArrayList<String>()
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 5) {
            val state = (t as? java.sql.SQLException)?.sqlState
            parts.add(t.javaClass.simpleName + (state?.let { "($it)" } ?: ""))
            t = t.cause; depth++
        }
        return parts.joinToString(" → ")
    }

    @Test
    fun q2_mode_b_classifies_every_fault_like_mode_a() {
        for (f in faults) {
            val a = runOne(f, "A", modulith = false)
            val b = runOne(f, "B", modulith = false)
            rows.add(a); rows.add(b)
            assertEquals(a.firstOutcome, b.firstOutcome, "outcome differs for ${f.name}: A=${a.firstFailure} B=${b.firstFailure}")
            assertEquals(a.result.substringBefore(':'), b.result.substringBefore(':'), f.name) // committed / failed
            assertEquals(a.deposits, b.deposits, f.name)
        }
    }

    @Test
    fun q4_modulith_rows_always_agree_with_event_rows_in_modes_b_and_c() {
        for (f in faults) {
            for (mode in listOf("B", "C")) {
                val r = runOne(f, mode, modulith = true)
                rows.add(r)
                assertEquals(r.deposits, r.publications, "events and publications disagree: $r")
                assertTrue(r.deposits <= 1, "written twice: $r")
                if (!f.name.startsWith("commit response lost")) assertEquals(r.deposits, r.received, "listener: $r")
                if (mode == "C") assertEquals(1, r.attempts, "mode C must not retry: $r")
            }
        }
        // Mode A with the same sink: there is no Spring transaction, so Modulith writes the publication row through
        // JdbcTemplate on ANOTHER, autocommitted connection, before our append, and the @TransactionalEventListener
        // never runs. Not atomic, and a re-run publishes again: phantom publications.
        val a = runOne(faults[0], "A", modulith = true)
        rows.add(a)
        assertEquals(1, a.deposits); assertEquals(1, a.publications); assertEquals(0, a.received)
        val conflict = runOne(faults.first { it.name.startsWith("version conflict") }, "A", modulith = true)
        rows.add(conflict)
        assertEquals(1, conflict.deposits); assertEquals(2, conflict.publications, "the failed attempt's publication survives"); assertEquals(0, conflict.received)
    }
}
