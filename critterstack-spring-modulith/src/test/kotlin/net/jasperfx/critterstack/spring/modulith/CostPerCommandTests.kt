package net.jasperfx.critterstack.spring.modulith

import net.jasperfx.weasel.*

import net.jasperfx.critterstack.spring.JoinedTransactions
import net.jasperfx.critterstack.spring.SpringStartedTransactions

import net.jasperfx.critterstack.spring.testing.JoinedService
import net.jasperfx.marten.*
import net.jasperfx.marten.testing.*
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import javax.sql.DataSource

/**
 * Spike 2 Q5: round trips, latency and allocations per command in modes A, B and C, with and without Modulith, and
 * with Modulith's publication insert folded into the store's composite.
 *
 * Allocation is read with com.sun.management.ThreadMXBean.getCurrentThreadAllocatedBytes, the counter JMH's
 * `-prof gc` reads, on the calling thread, over 2,000 commands after 3,000 warm-up commands. Work Modulith does on its
 * async listener threads (completing the publication) is NOT on the calling thread and is reported separately.
 */
class CostPerCommandTests {
    companion object {
        lateinit var plain: ConfigurableApplicationContext
        lateinit var fold: ConfigurableApplicationContext
        lateinit var mapped: ConfigurableApplicationContext
        lateinit var mappedFold: ConfigurableApplicationContext
        lateinit var direct: DataSource

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset(); Toxi.clear()
            plain = SpringCtx.start(proxied = true, maxPool = 4)
            fold = SpringCtx.start(proxied = true, maxPool = 4, foldIn = true, extra = mapOf("spring.modulith.events.jdbc.schema-initialization.enabled" to false))
            mapped = SpringCtx.start(proxied = true, maxPool = 4, extra = mapOf("spike.json-mapper-bean" to true, "spring.modulith.events.jdbc.schema-initialization.enabled" to false))
            mappedFold = SpringCtx.start(proxied = true, maxPool = 4, foldIn = true, extra = mapOf("spike.json-mapper-bean" to true, "spring.modulith.events.jdbc.schema-initialization.enabled" to false))
            direct = Db.dataSource(maxPool = 2)
        }

        @JvmStatic @AfterAll fun stop() { Toxi.clear(); plain.close(); fold.close(); mapped.close(); mappedFold.close(); (direct as AutoCloseable).close() }
    }

    class Variant(val name: String, val ctx: ConfigurableApplicationContext, val mode: Char, val modulith: Boolean)

    private val opts = PipelineOptions.builder().stateFromSnapshot(true).build() // constant-size load: the snapshot, not a growing stream

    private fun invoker(v: Variant): (UUID, Long) -> Unit {
        val ds = v.ctx.getBean(DataSource::class.java)
        val p = PipelineStore.pipeline(ds, opts)
        if (v.modulith) p.eventSink = SpringEventSink(v.ctx, if (v.ctx === fold || v.ctx === mappedFold) v.ctx.getBean(PublicationFoldIn::class.java) else null)
        return when (v.mode) {
            'A' -> { s, a -> p.handle(Accounts, Accounts.Deposit(s, a)) }
            'B' -> { p.transactions = SpringStartedTransactions(v.ctx.getBean(PlatformTransactionManager::class.java), ds); { s, a -> p.handle(Accounts, Accounts.Deposit(s, a)) } }
            else -> {
                p.transactions = JoinedTransactions(ds)
                val svc = v.ctx.getBean(JoinedService::class.java)
                svc.pipeline = p
                { s, a -> svc.deposit(s, a) }
            }
        }
    }

    @Test @Tag("disruptive") // adds Toxiproxy toxics, shared across lanes
    fun q5_round_trips_latency_and_allocation_per_command() {
        val variants = listOf(
            Variant("A owned", plain, 'A', false),
            Variant("B pipeline-started Spring tx", plain, 'B', false),
            Variant("B + Modulith", plain, 'B', true),
            Variant("B + Modulith, publication folded in", fold, 'B', true),
            Variant("B + Modulith, with a `JsonMapper` bean", mapped, 'B', true),
            Variant("B + Modulith, `JsonMapper` bean, folded in", mappedFold, 'B', true),
            Variant("C joined (`@Transactional` proxy)", plain, 'C', false),
            Variant("C + Modulith", plain, 'C', true),
            Variant("C + Modulith, publication folded in", fold, 'C', true),
        )
        Results.line("s2-q5", "| variant | Syncs / command (calling thread) | Syncs: command + Modulith's async listener | ms / command at 0 ms | at 1 ms | at 20 ms | B / command (calling thread) | above A |")
        Results.line("s2-q5", "|---|---|---|---|---|---|---|---|")
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        var baseline = 0.0
        for (v in variants) {
            val run = invoker(v)
            val stream = UUID.randomUUID().also { PipelineStore.pipeline(direct, opts).handle(Accounts, Accounts.Open(it)) }
            var amount = 1L
            // Allocation, at 0 ms.
            repeat(3_000) { run(stream, amount++) }
            val b0 = mx.currentThreadAllocatedBytes
            val n = 2_000
            repeat(n) { run(stream, amount++) }
            val perCommand = (mx.currentThreadAllocatedBytes - b0).toDouble() / n
            if (v.mode == 'A') baseline = perCommand
            // Round trips, one warm command.
            val syncs = WireCounter(onlyThread = Thread.currentThread()).use { w -> run(stream, amount++); w.syncs.get() }
            drain()
            // The async listener's own round trips: every thread but this one, while one command's publication completes.
            val listenerSyncs = WireCounter(excludeThread = Thread.currentThread()).use { w -> run(stream, amount++); drain(); Thread.sleep(200); w.syncs.get() }
            val allSyncs = "$syncs + $listenerSyncs"
            // Latency.
            val ms = listOf(0L, 1L, 20L).map { lat ->
                Toxi.latency(lat)
                repeat(3) { run(stream, amount++) }
                val t0 = System.nanoTime()
                repeat(10) { run(stream, amount++) }
                Toxi.clear()
                (System.nanoTime() - t0) / 10 / 1e6
            }
            Results.line("s2-q5", "| ${v.name} | $syncs | $allSyncs | ${"%.2f".format(ms[0])} | ${"%.2f".format(ms[1])} | ${"%.1f".format(ms[2])} | ${"%,.0f".format(perCommand)} | ${if (v.mode == 'A') "—" else "%+,.0f".format(perCommand - baseline)} |")
            if (v.modulith && (v.ctx === fold || v.ctx === mappedFold)) assertEquals(3, syncs, "the fold-in should cost no extra round trip")
        }
        // The fold-in must be a real Modulith publication: completed by the listener like any other.
        val waited = drain()
        val incomplete = Db.scalarLong("select count(*) from event_publication where completion_date is null")
        val total = Db.scalarLong("select count(*) from event_publication")
        Results.line("s2-q5", "\nPublications after the run: $total; incomplete after draining the async listener backlog (${waited} ms): $incomplete. Folded-in rows are completed by the listener exactly like Modulith's own.")
        assertEquals(0, incomplete)
    }

    /** Wait until Modulith's async listeners have completed every publication. Returns the wait in ms. */
    private fun drain(): Long {
        val t0 = System.currentTimeMillis()
        while (Db.scalarLong("select count(*) from event_publication where completion_date is null") > 0 && System.currentTimeMillis() - t0 < 60_000) Thread.sleep(50)
        return System.currentTimeMillis() - t0
    }
}
