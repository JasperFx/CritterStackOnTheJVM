package net.jasperfx.critterstack.spring

import net.jasperfx.weasel.*

import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.postgresql.PGConnection
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.transaction.PlatformTransactionManager
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

class FootgunAndConcurrencyTests {
    companion object {
        lateinit var ctx: ConfigurableApplicationContext
        lateinit var ds: DataSource
        lateinit var svc: JoinedService
        lateinit var direct: DataSource

        @JvmStatic @BeforeAll fun start() {
            Db.resetSchema(); Toxi.clear()
            ctx = SpringCtx.start(proxied = false, maxPool = 16, connectionTimeoutMs = 10_000)
            ds = ctx.getBean(DataSource::class.java); svc = ctx.getBean(JoinedService::class.java)
            direct = Db.dataSource(maxPool = 4)
        }

        @JvmStatic @AfterAll fun stop() { ctx.close(); (direct as AutoCloseable).close() }
    }

    private fun newStream(): UUID = UUID.randomUUID().also { CommandPipeline(direct).handle(Accounts, Accounts.Open(it)) }
    private fun deposits(stream: UUID) = Db.scalarLong("select count(*) from mt_events where stream_id = ? and type = 'deposited'", stream)

    // ---------------- Q6 ----------------

    @Test
    fun q6_owned_mode_inside_an_active_transaction_on_the_same_data_source() {
        val stream = newStream()
        // 1. What it would do with the guard off: a second connection, a second transaction, committed independently.
        val unguarded = CommandPipeline(ds, PipelineOptions.builder().allowAmbientTransaction(true).build())
        var storePid = -1
        unguarded.beforeAppend = CommandPipeline.AttemptHook { _, c -> storePid = c.unwrap(PGConnection::class.java).backendPID }
        var outerPid = -1
        runCatching {
            svc.inTransaction {
                outerPid = svc.jdbc.queryForObject("select pg_backend_pid()", Int::class.java)!!
                unguarded.handle(Accounts, Accounts.Deposit(stream, 1))
                throw IllegalStateException("the caller rolls back")
            }
        }
        val survived = deposits(stream)
        Results.line("s2-q6", "Owned mode inside `@Transactional` on the same DataSource, guard OFF: the store ran on backend $storePid, the caller on $outerPid; the caller rolled back and the store's deposit survived ($survived row). Two transactions, silently.")
        assertNotEquals(outerPid, storePid); assertEquals(1, survived)

        // 2. The guard (default): fail fast, naming the opt-ins.
        val guarded = CommandPipeline(ds)
        val guardedAttempts = java.util.concurrent.atomic.AtomicInteger()
        guarded.observer = PhaseHooks.attemptsFailed { _, _, _ -> guardedAttempts.incrementAndGet() }
        val e = assertThrows(AmbientTransactionException::class.java) { svc.inTransaction { guarded.handle(Accounts, Accounts.Deposit(stream, 2)) } }
        assertTrue(e.message!!.contains("mode C") && e.message!!.contains("mode B"))
        assertEquals(1, deposits(stream))
        // #10: the refusal is Deterministic and attempted once. Before, it was classified NotStarted (Phase.Acquire)
        // and re-run until the pipeline's 12 attempts ran out.
        assertEquals(1, guardedAttempts.get())
        Results.line("s2-q6", "Guard ON (the default): `AmbientTransactionException` before anything is acquired or sent; the message names both opt-ins and `allowAmbientTransaction`.")

        // 3. A transaction on a DIFFERENT DataSource is not this store's business.
        svc.inTransaction { CommandPipeline(direct).handle(Accounts, Accounts.Deposit(stream, 3)) }
        assertEquals(2, deposits(stream))
        // 4. Mode B refuses to start inside an existing transaction too.
        val b = CommandPipeline(ds).also { it.transactions = SpringStartedTransactions(ctx.getBean(PlatformTransactionManager::class.java), ds) }
        assertThrows(IllegalStateException::class.java) { svc.inTransaction { b.handle(Accounts, Accounts.Deposit(stream, 4)) } }
        Results.line("s2-q6", "A Spring transaction on a different DataSource does not trip the guard; mode B also refuses to start inside an active transaction (it would silently become mode C).")

        // Cost of the guard: two MethodHandle calls and a ThreadLocal map lookup.
        val n = 2_000_000
        var hits = 0
        repeat(200_000) { if (AmbientSpring.transactionBoundTo(ds)) hits++ }
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val b0 = mx.currentThreadAllocatedBytes
        val t0 = System.nanoTime()
        repeat(n) { if (AmbientSpring.transactionBoundTo(ds)) hits++ }
        val ns = (System.nanoTime() - t0).toDouble() / n
        val bytes = (mx.currentThreadAllocatedBytes - b0).toDouble() / n
        Results.line("s2-q6", "Guard cost, no transaction active: ${"%.1f".format(ns)} ns and ${"%.2f".format(bytes)} B per check (ThreadMXBean, $n checks). Spring is found reflectively, so the core keeps no Spring dependency.")
        assertEquals(0, hits)
    }

    // ---------------- Q1 in mode B, with Modulith, on virtual threads ----------------

    @Test
    fun q1_mode_b_with_modulith_under_contention_loses_nothing_and_publishes_exactly_once() {
        val stream = newStream()
        val p = CommandPipeline(ds).also {
            it.transactions = SpringStartedTransactions(ctx.getBean(PlatformTransactionManager::class.java), ds)
            it.eventSink = SpringEventSink(ctx)
        }
        val ok = Collections.synchronizedList(ArrayList<Long>())
        val failed = Collections.synchronizedList(ArrayList<Throwable>())
        val attempts = Collections.synchronizedList(ArrayList<Int>())
        val next = AtomicLong(1)
        Executors.newVirtualThreadPerTaskExecutor().use { ex ->
            repeat(8) { ex.submit { repeat(25) {
                val a = next.getAndIncrement()
                try { attempts.add(p.handle(Accounts, Accounts.Deposit(stream, a)).attempts); ok.add(a) } catch (e: Throwable) { failed.add(e) }
            } } }
        }
        val db = Accounts.persisted(stream)
        val pubs = Db.scalarLong("select count(*) from event_publication where serialized_event like ?", "%$stream%")
        val rec = ctx.getBean(Recorder::class.java)
        val deadline = System.currentTimeMillis() + 5000
        while (rec.received.count { it.stream == stream } < ok.size && System.currentTimeMillis() < deadline) Thread.sleep(25)
        val received = rec.received.count { it.stream == stream }
        Results.line("s2-q1-modeB", "Mode B + Modulith, 8 virtual threads x 25 deposits on one stream: committed ${ok.size}, failed ${failed.size}, attempts mean ${"%.2f".format(attempts.average())} / max ${attempts.maxOrNull()}; events ${db.events - 1}, snapshot ${db.snapshotBalance} = ${ok.sum()}, publication rows $pubs, listener received $received.")
        assertEquals(ok.size.toLong(), db.events - 1); assertEquals(ok.sum(), db.snapshotBalance); assertEquals(ok.size.toLong(), pubs); assertEquals(ok.size, received)
    }
}
