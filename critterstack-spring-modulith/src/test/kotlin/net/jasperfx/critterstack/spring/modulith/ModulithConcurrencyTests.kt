package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.critterstack.spring.SpringStartedTransactions
import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.transaction.PlatformTransactionManager
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * Spike 2 Q1 in mode B, with Modulith, on virtual threads (was part of critterstack-spring's
 * FootgunAndConcurrencyTests, which keeps Q6).
 */
class ModulithConcurrencyTests {
    companion object {
        lateinit var ctx: ConfigurableApplicationContext
        lateinit var ds: DataSource
        lateinit var direct: DataSource

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset(); Toxi.clear()
            ctx = SpringCtx.start(proxied = false, maxPool = 16, connectionTimeoutMs = 10_000)
            ds = ctx.getBean(DataSource::class.java)
            direct = Db.dataSource(maxPool = 4)
        }

        @JvmStatic @AfterAll fun stop() { ctx.close(); (direct as AutoCloseable).close() }
    }

    private fun newStream(): UUID = UUID.randomUUID().also { PipelineStore.pipeline(direct).handle(Accounts, Accounts.Open(it)) }

    @Test
    fun q1_mode_b_with_modulith_under_contention_loses_nothing_and_publishes_exactly_once() {
        val stream = newStream()
        val p = PipelineStore.pipeline(ds).also {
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
