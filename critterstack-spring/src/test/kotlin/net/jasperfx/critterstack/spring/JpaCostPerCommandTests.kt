package net.jasperfx.critterstack.spring

import com.sun.management.OperatingSystemMXBean
import com.sun.management.ThreadMXBean
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.PipelineOptions
import net.jasperfx.marten.testing.Accounts
import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.weasel.testing.*
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import java.lang.management.ManagementFactory
import java.util.UUID
import javax.sql.DataSource

/**
 * Issue #14: spike 2 Q5's cost per command, for mode B under `JpaTransactionManager`, with mode A and mode B under
 * `JdbcTransactionManager` from the same run on the same pool. The same workload and the same counter: one deposit with
 * the state from the snapshot, `ThreadMXBean`'s allocated bytes on the calling thread.
 */
class JpaCostPerCommandTests {
    companion object {
        lateinit var jpa: ConfigurableApplicationContext
        lateinit var lazy: ConfigurableApplicationContext
        lateinit var flushFirst: ConfigurableApplicationContext
        lateinit var direct: DataSource

        @JvmStatic @BeforeAll fun start() {
            PipelineStore.reset(); Toxi.clear(); AppEntry.createTable()
            jpa = JpaCtx.start(maxPool = 4)
            lazy = JpaCtx.start(maxPool = 4, poolAutoCommit = false)
            flushFirst = JpaCtx.start(maxPool = 4, flushFirst = true)
            direct = Db.dataSource(maxPool = 2)
        }

        @JvmStatic @AfterAll fun stop() { Toxi.clear(); jpa.close(); lazy.close(); flushFirst.close(); (direct as AutoCloseable).close() }
    }

    private val opts = PipelineOptions.builder().stateFromSnapshot(true).build() // constant-size load: the snapshot, not a growing stream

    private inner class Variant(val name: String, val syncs: Int, ctx: ConfigurableApplicationContext, manager: PlatformTransactionManager?, entity: Boolean = false) {
        private val pipeline = PipelineStore.pipeline(ctx.getBean(DataSource::class.java), opts)
        private val stream = UUID.randomUUID().also { PipelineStore.pipeline(direct, opts).handle(Accounts, Accounts.Open(it)) }
        private var amount = 1L
        val bytes = ArrayList<Double>()

        init {
            if (manager != null) pipeline.transactions = SpringStartedTransactions(manager, ctx.getBean(DataSource::class.java))
            if (entity) {
                val em = JpaCtx.entityManager(ctx)
                pipeline.eventSink = CommandPipeline.EventSink { s, _, _, _ -> UUID.randomUUID().let { em.persist(AppEntry(it, s, it.toString())) } }
            }
        }

        fun run(times: Int = 1) = repeat(times) { pipeline.handle(Accounts, Accounts.Deposit(stream, amount++)) }

        /** The median of [times] commands, one by one. */
        fun medianMs(times: Int): Double {
            run(3)
            val all = DoubleArray(times) { val t0 = System.nanoTime(); run(); (System.nanoTime() - t0) / 1e6 }
            all.sort()
            return all[times / 2]
        }
    }

    @Test @Tag("disruptive") // adds Toxiproxy toxics, shared across lanes
    fun q5_round_trips_latency_and_allocation_per_command_under_jpa() {
        fun manager(ctx: ConfigurableApplicationContext) = ctx.getBean(PlatformTransactionManager::class.java)
        val variants = listOf(
            Variant("A owned", 3, jpa, null),
            Variant("B, `JdbcTransactionManager`", 3, jpa, JdbcTransactionManager(jpa.getBean(DataSource::class.java))),
            Variant("B, `JpaTransactionManager`, the handler never touches JPA", 3, jpa, manager(jpa)),
            Variant("the same, pool auto-commit off", 3, lazy, manager(lazy)),
            Variant("the same, `status.flush()` right before the commit", 3, flushFirst, manager(flushFirst)),
            Variant("B, `JpaTransactionManager`, the handler persists one entity", 4, jpa, manager(jpa), entity = true),
            Variant("the same, `status.flush()` right before the commit", 4, flushFirst, manager(flushFirst), entity = true),
        )
        val os = ManagementFactory.getOperatingSystemMXBean() as OperatingSystemMXBean
        val server = Db.connect().use { it.metaData.databaseProductVersion }
        val name = "s2-jpa-q5"
        Results.line(name, "Measured with ${Runtime.getRuntime().availableProcessors()} cores and ${os.totalMemorySize shr 30} GiB of memory visible to the JVM, Java ${Runtime.version()}, PostgreSQL $server.\n")

        // Allocation at 0 ms: every variant warmed up first, then three rounds over all of them.
        val mx = ManagementFactory.getThreadMXBean() as ThreadMXBean
        for (v in variants) v.run(3_000)
        val n = 1_000
        repeat(3) { for (v in variants) { val b0 = mx.currentThreadAllocatedBytes; v.run(n); v.bytes.add((mx.currentThreadAllocatedBytes - b0).toDouble() / n) } }
        val baseline = variants[0].bytes.sorted()[1]

        Results.line(name, "| variant | Syncs / command | ms / command (median) at 0 ms | at 1 ms | at 20 ms | B / command, median of 3 × 1,000 (range) | above A |")
        Results.line(name, "|---|---|---|---|---|---|---|")
        for (v in variants) {
            val syncs = WireCounter(onlyThread = Thread.currentThread()).use { w -> v.run(); w.syncs.get() }
            val ms = listOf(0L to 200, 1L to 60, 20L to 15).map { (latency, times) -> Toxi.latency(latency); v.medianMs(times).also { Toxi.clear() } }
            val b = v.bytes.sorted()
            Results.line(name, "| ${v.name} | $syncs | ${"%.2f".format(ms[0])} | ${"%.2f".format(ms[1])} | ${"%.1f".format(ms[2])} | " +
                "${"%,.0f".format(b[1])} (${"%,.0f".format(b[0])}–${"%,.0f".format(b[2])}) | ${if (v === variants[0]) "—" else "%+,.0f".format(b[1] - baseline)} |")
            assertEquals(v.syncs, syncs, v.name)
        }
    }
}
