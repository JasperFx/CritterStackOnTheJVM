package net.jasperfx.spikes.daemon

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.daemon.DaemonMode
import net.jasperfx.marten.DocumentStore
import net.jasperfx.projections.AsyncOptions
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.time.Duration

/** Marten 10.7.0's daemon beside this one, on the same events: rows, round trips, and one shard shared by both. */
class DaemonInteropTests {
    private lateinit var pool: HikariDataSource
    private lateinit var store: DocumentStore
    private val opened = ArrayList<AutoCloseable>()
    private val schema = "spike_daemon_interop"

    @BeforeEach fun open() {
        DotnetDaemon.assumeAvailable()
        Db.exec("drop schema if exists spike_daemon_interop cascade")
        pool = Trips.pool()
        store = Trips.store(schema, pool)
        store.storage.applyAllConfiguredChangesToDatabase()
    }

    @AfterEach fun close() {
        opened.asReversed().forEach { it.close() }
        if (::store.isInitialized) { store.close(); pool.close() }
    }

    private fun <T : AutoCloseable> T.closed(): T = also { opened += it }
    private fun lastSequence(): Long = Db.scalarLong("select last_value from spike_daemon_interop.mt_events_sequence")
    private fun row(): Long = Db.scalarLong("select coalesce((select last_seq_id from spike_daemon_interop.mt_event_progression where name = 'Trip:All'), 0)")

    private fun locks(): Long = Db.scalarLong(
        "select count(*) from pg_locks where locktype = 'advisory' and granted and objid = ?",
        DaemonNode.lockIdOf(schema, Trips.SHARD, Trips.settings()).toLong(),
    )

    @Test fun both_daemons_leave_the_same_rows() {
        Trips.append(store, 60)
        DotnetDaemon(schema).use { it.ask("append 60 3"); it.ask("start solo"); await(".NET") { row() == lastSequence() } }
        Consistency.check(schema, lastSequence())
        Db.exec("create table spike_daemon_interop.dotnet_trips as select id, data, mt_version from spike_daemon_interop.mt_doc_trip")
        Db.exec("create table spike_daemon_interop.dotnet_progression as select * from spike_daemon_interop.mt_event_progression where name = 'Trip:All'")

        Db.exec("delete from spike_daemon_interop.mt_doc_trip")
        Db.exec("delete from spike_daemon_interop.mt_event_progression")
        Trips.node(store).use { it.start(); await("the JVM") { it.shard.position == lastSequence() } }
        Consistency.check(schema, lastSequence())

        assertEquals(
            0,
            Db.scalarLong(
                "select count(*) from spike_daemon_interop.dotnet_trips n full join spike_daemon_interop.mt_doc_trip j using (id) " +
                    "where n.id is null or j.id is null or n.data::text <> j.data::text or n.mt_version <> j.mt_version",
            ),
        )
        // every column but the time of the write and the ones Marten's daemon keeps its status in, which this one does
        // not write (EnableExtendedProgressionTracking, on by default since 10.0)
        assertEquals(
            1,
            Db.scalarLong(
                "select count(*) from spike_daemon_interop.dotnet_progression n join spike_daemon_interop.mt_event_progression j using (name) " +
                    "where to_jsonb(n) - array['last_updated', 'heartbeat', 'agent_status', 'running_on_node', 'parked_count'] = " +
                    "to_jsonb(j) - array['last_updated', 'heartbeat', 'agent_status', 'running_on_node', 'parked_count']",
            ),
        )
        assertEquals(
            1,
            Db.scalarLong(
                "select count(*) from spike_daemon_interop.dotnet_progression n join spike_daemon_interop.mt_event_progression j using (name) " +
                    "where n.heartbeat is not null and n.agent_status is not null and j.heartbeat is null and j.agent_status is null",
            ),
        )
    }

    @Test fun round_trips_of_a_page() {
        Trips.append(store, 40)
        val evidence = StringBuilder("# One page: 40 streams started, then 40 more, batch size 1,000\n\nCounted by one proxy for both (a round trip starts with a message sent while the server owes no answer). The high-water agent's are left out.\n")
        val first = lastSequence()

        fun measured(name: String, proxy: PostgresProxy, position: () -> Long): List<PostgresProxy.Trip> {
            await("$name, the first page") { position() == first || position() == lastSequence() }
            Thread.sleep(300)
            proxy.trips.clear()
            Trips.append(store, 40, perSave = 40) // one save, so that no poll finds half of it
            await("$name, the measured page") { position() == lastSequence() }
            Thread.sleep(100)
            val page = proxy.trips.filter { trip -> trip.statements.none { it.contains("HighWater") } && trip.statements.any { SHARD.containsMatchIn(it) || it.trim().equals("commit", true) || it.contains("mt_doc_trip") } }
            evidence.append("\n## ").append(name).append(": ").append(page.size).append(" round trips\n\n```\n")
            page.forEach { evidence.append(it.toString().replace(Regex("\\s+"), " ").take(1200)).append("\n") }
            evidence.append("```\n")
            return page
        }

        val jvmProxy = PostgresProxy(Db.directPort).closed()
        val jvmPool = Trips.pool(jvmProxy.port).closed()
        val jvmStore = Trips.store(schema, jvmPool).closed()
        val jvm = Trips.node(jvmStore, options = AsyncOptions().batchSize(1000)).use { node ->
            node.start()
            measured("JVM", jvmProxy) { node.shard.position }
        }

        Db.exec("delete from spike_daemon_interop.mt_event_progression")
        Db.exec("delete from spike_daemon_interop.mt_doc_trip")
        val dotnetProxy = PostgresProxy(Db.directPort).closed()
        val dotnet = DotnetDaemon(schema, dotnetProxy.port, "--batch", "1000").use { console ->
            console.ask("start solo")
            await(".NET, everything stored") { row() == lastSequence() }
            measured(".NET Marten 10.7.0", dotnetProxy) { row() }
        }
        File(DotnetDaemon.directory, "round-trips.md").writeText(evidence.toString())
        assertEquals(4, jvm.size, evidence.toString())
        assertTrue(dotnet.size >= jvm.size, evidence.toString())
    }

    @Test fun both_ask_for_the_same_lock_and_only_one_leads() {
        val console = DotnetDaemon(schema).closed()
        val status = console.ask("start hotcold")
        val lockId = DaemonNode.lockIdOf(schema, Trips.SHARD, Trips.settings())
        assertEquals(lockId, status["lockId"].asInt())
        Trips.append(store, 30)
        await(".NET leads") { row() == lastSequence() }

        val node = Trips.node(store, Trips.settings(DaemonMode.HOT_COLD)).closed().start()
        Thread.sleep(500)
        assertFalse(node.leads)

        // .NET ends, the JVM goes on from its row
        console.ask("stop")
        Trips.append(store, 30)
        await("the JVM took over") { node.shard.position == lastSequence() }
        Consistency.check(schema, lastSequence())

        // and the other way round
        console.ask("start hotcold")
        Thread.sleep(500)
        assertTrue(node.leads)
        node.close()
        Trips.append(store, 30)
        await(".NET took over") { row() == lastSequence() }
        Consistency.check(schema, lastSequence())
    }

    @Test fun a_dotnet_leader_that_dies_is_followed_by_the_jvm() {
        val console = DotnetDaemon(schema).closed()
        console.ask("start hotcold")
        Trips.append(store, 30)
        await(".NET leads") { row() == lastSequence() }
        val node = Trips.node(store, Trips.settings(DaemonMode.HOT_COLD)).closed().start()
        console.kill()
        Trips.append(store, 30)
        await("the JVM took over", Duration.ofSeconds(30)) { node.shard.position == lastSequence() }
        Consistency.check(schema, lastSequence())
    }

    /** What a stop in the middle of a backlog leaves, and how long it takes, on both sides. */
    @Test fun a_stop_in_the_middle_of_a_backlog() {
        val evidence = StringBuilder("# A stop in the middle of a backlog\n\n4,000 streams, batch size 500, hopper 5,000, stopped once the row is past 2,000.\n\n| runtime | attempt | the row when asked to stop | after | stopped in |\n|---|---|---|---|---|\n")
        Trips.append(store, 4_000)
        repeat(3) { attempt ->
            Db.exec("delete from spike_daemon_interop.mt_event_progression")
            Db.exec("delete from spike_daemon_interop.mt_doc_trip")
            DotnetDaemon(schema, Db.directPort, "--batch", "500", "--hopper", "5000").use { console ->
                console.ask("start solo")
                await(".NET, the middle") { row() > 2_000 }
                val before = row()
                val took = console.ask("stop")["milliseconds"].asLong()
                evidence.append("| .NET | ${attempt + 1} | $before | ${row()} | $took ms |\n")
            }
            Consistency.check(schema, row())

            Db.exec("delete from spike_daemon_interop.mt_event_progression")
            Db.exec("delete from spike_daemon_interop.mt_doc_trip")
            val node = Trips.node(store, options = AsyncOptions().batchSize(500).maximumHopperSize(5_000)).closed().start()
            await("the JVM, the middle") { row() > 2_000 }
            val before = row()
            val started = System.nanoTime()
            node.close()
            val took = (System.nanoTime() - started) / 1_000_000
            evidence.append("| JVM | ${attempt + 1} | $before | ${row()} | $took ms |\n")
            Consistency.check(schema, row())
        }
        File(DotnetDaemon.directory, "stop-in-the-middle.md").writeText(evidence.toString())
    }

    /**
     * marten#6056: both nodes lose the database, the one that did not lead is back first, and the old leader has not
     * asked for its lock again when it is back too. Marten's outcome is written down; this side's is asserted.
     */
    @Test fun an_outage_of_both_nodes_and_the_old_leader_back_second() {
        val evidence = StringBuilder("# An outage of both nodes (marten#6056)\n\nThe leadership is polled every 2 s. A runtime is `stuck` when no event is projected for 15 s after the outage.\n\n| runtime | attempt | outcome | events behind | lock held | first node's agent | second node's agent |\n|---|---|---|---|---|---|---|\n")
        val first = PostgresProxy(Db.directPort).closed()
        val second = PostgresProxy(Db.directPort).closed()

        fun outage(appending: () -> Unit) {
            first.goAway(); second.goAway()
            Trips.append(store, 20)
            Thread.sleep(1_000)
            second.restore()
            Thread.sleep(500)
            first.restore()
            repeat(40) { appending(); Thread.sleep(100) }
        }

        Trips.append(store, 20)
        for (attempt in 1..6) {
            Db.exec("delete from spike_daemon_interop.mt_event_progression")
            Db.exec("delete from spike_daemon_interop.mt_doc_trip")
            val a = DotnetDaemon(schema, first.port, "--leadership", "2000")
            val b = DotnetDaemon(schema, second.port, "--leadership", "2000")
            try {
                a.ask("start hotcold")
                await(".NET's first node leads") { a.position == lastSequence() || row() == lastSequence() }
                b.ask("start hotcold")
                outage { Trips.append(store, 2) }
                val caught = runCatching { await("", Duration.ofSeconds(15)) { row() == lastSequence() } }.isSuccess
                evidence.append("| .NET | $attempt | ${if (caught) "caught up" else "stuck"} | ${lastSequence() - row()} | ${locks() == 1L} | ${a.agent} | ${b.agent} |\n")
            } finally {
                a.kill(); b.kill()
            }
            await("the locks of the ended processes") { locks() == 0L }
        }

        val settings = Trips.settings(DaemonMode.HOT_COLD).leadershipPollingTime(2_000)
        for (attempt in 1..6) {
            Trips.pool(first.port).use { p1 -> Trips.pool(second.port).use { p2 ->
                Trips.store(schema, p1).use { s1 -> Trips.store(schema, p2).use { s2 ->
                    Trips.node(s1, settings).use { a -> Trips.node(s2, settings).use { b ->
                        a.start()
                        await("the JVM's first node leads") { a.leads }
                        b.start()
                        outage { Trips.append(store, 2) }
                        await("the JVM after the outage, attempt $attempt") { row() == lastSequence() }
                        evidence.append("| JVM | $attempt | caught up | ${lastSequence() - row()} | ${locks() == 1L} | ${a.shard.status} | ${b.shard.status} |\n")
                    } }
                } }
            } }
            Consistency.check(schema, lastSequence())
        }
        File(DotnetDaemon.directory, "outage-of-both.md").writeText(evidence.toString())
    }

    private companion object {
        val SHARD = Regex("stream_type|last_seq_id = |into .*mt_event_progression", RegexOption.IGNORE_CASE)
    }
}
