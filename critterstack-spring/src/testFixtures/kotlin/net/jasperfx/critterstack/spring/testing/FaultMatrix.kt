package net.jasperfx.critterstack.spring.testing

import net.jasperfx.weasel.*

import eu.rekawek.toxiproxy.model.ToxicDirection
import net.jasperfx.critterstack.spring.JoinedTransactions
import net.jasperfx.critterstack.spring.SpringStartedTransactions
import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.postgresql.PGConnection
import org.springframework.context.ApplicationContext
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * Spike 2 Q2 + Q4's harness: spike 1's fault injections through mode A (owned), mode B (pipeline-started Spring
 * transaction) and mode C (joined). Each fault fires on attempt 1 only. Shared by `critterstack-spring`'s
 * FaultMatrixTests (Q2, no Modulith) and `critterstack-spring-modulith`'s ModulithFaultMatrixTests (Q4), which
 * passes [modulith] for its session listener and its publication and listener counts.
 *
 * [main] and [tiny] (a pool of 1, for exhaustion) are Spring contexts with a DataSource, a PlatformTransactionManager
 * and a [JoinedService]; [direct] is a DataSource outside Spring.
 */
class FaultMatrix(
    private val main: ApplicationContext,
    private val tiny: ApplicationContext,
    private val direct: DataSource,
    private val modulith: Modulith? = null,
) {
    /** What the Modulith rows add: the session listener, and the publication rows and listener deliveries for a stream. */
    interface Modulith {
        fun sessionListener(ctx: ApplicationContext): DocumentSessionListener
        fun publications(stream: UUID): Long
        fun received(ctx: ApplicationContext, stream: UUID): Long
    }

    /** [publications] and [received] are null when the run has no Modulith (Q2). */
    data class Row(val fault: String, val mode: String, val firstFailure: String, val firstOutcome: String, val attempts: Int,
                   val result: String, val deposits: Long, val publications: Long?, val received: Long?)

    /** Fault hooks. Every hook gets the attempt number; faults fire on attempt 1. */
    open class Fault(val name: String, val iso: Int = Connection.TRANSACTION_READ_COMMITTED, val tinyPool: Boolean = false,
                     val amount: Long = 7, val refuse: Boolean = false) {
        open fun before(stream: UUID, ds: DataSource) {}
        open fun onAcquire(attempt: Int) {}
        open fun beforeAppend(attempt: Int, conn: Connection, stream: UUID) {}
        open fun onCommit(attempt: Int) {}
        open fun after() { Toxi.clear() }
    }

    val faults: List<Fault> = listOf(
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
                lock = Db.connect().also { it.autoCommit = false; Db.execOn(it, "select * from command_pipeline.mt_doc_target where id = ? for update", stream) }
            }
            override fun onAcquire(attempt: Int) { if (attempt == 2) release() }
            fun release() { lock?.let { if (!it.isClosed) { it.rollback(); it.close() } } }
            override fun after() { release(); super.after() }
        },
        object : Fault("version conflict at ReadCommitted (MT003)") {
            override fun beforeAppend(attempt: Int, conn: Connection, stream: UUID) { if (attempt == 1) PipelineStore.pipeline(direct).handle(Accounts, Accounts.Deposit(stream, 1000)) }
        },
        object : Fault("serialization failure at Serializable (40001)", iso = Connection.TRANSACTION_SERIALIZABLE) {
            override fun beforeAppend(attempt: Int, conn: Connection, stream: UUID) { if (attempt == 1) PipelineStore.pipeline(direct).handle(Accounts, Accounts.Deposit(stream, 1000)) }
        },
        object : Fault("commit response lost (timeout toxic)") {
            override fun onCommit(attempt: Int) { if (attempt == 1) Toxi.timeout(ToxicDirection.DOWNSTREAM) }
        },
    )

    fun fault(namePrefix: String): Fault = faults.first { it.name.startsWith(namePrefix) }

    fun runOne(fault: Fault, mode: String, withModulith: Boolean): Row {
        val ctx = if (fault.tinyPool) tiny else main
        val ds = ctx.getBean(DataSource::class.java)
        val stream = UUID.randomUUID()
        PipelineStore.pipeline(direct).handle(Accounts, Accounts.Open(stream))
        val listeners = if (withModulith) listOf(checkNotNull(modulith) { "this matrix has no Modulith" }.sessionListener(ctx)) else emptyList()
        val p = PipelineStore.pipeline(ds, PipelineOptions.builder().isolation(fault.iso).build(), listeners)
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
        val deposits = Db.scalarLong("select count(*) from command_pipeline.mt_events where stream_id = ? and type = 'deposited' and (data->>'amount')::bigint = ?", stream, fault.amount)
        val pubs = modulith?.publications(stream)
        val received = modulith?.let { m ->
            val deadline = System.currentTimeMillis() + 1500
            while (m.received(ctx, stream) < deposits && System.currentTimeMillis() < deadline) Thread.sleep(25)
            m.received(ctx, stream)
        }
        return Row(fault.name, mode + if (withModulith) " + Modulith" else "", firstFailure, firstOutcome, attempts, result, deposits, pubs, received)
    }

    companion object {
        /** Writes [rows] to build/spike-results/[name].md. */
        fun write(name: String, rows: List<Row>) {
            Results.line(name, "| fault | mode | attempt-1 failure | attempt-1 outcome | attempts | result | deposits committed | publication rows | listener received |")
            Results.line(name, "|---|---|---|---|---|---|---|---|---|")
            for (r in rows) Results.line(name, "| ${r.fault} | ${r.mode} | ${r.firstFailure} | ${r.firstOutcome} | ${r.attempts} | ${r.result} | ${r.deposits} | ${r.publications ?: "–"} | ${r.received ?: "–"} |")
        }

        fun chain(e: Throwable): String {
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
    }
}
