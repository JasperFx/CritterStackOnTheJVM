package net.jasperfx.spikes.daemon

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.events.daemon.DaemonMode
import net.jasperfx.marten.DocumentStore
import net.jasperfx.projections.AsyncOptions
import net.jasperfx.spikes.daemon.PostgresProxy.Fault
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Duration

/** Points 5 and 6 of #53: who runs the daemon, and what a cut connection does to it. */
class DaemonNodeTests {
    private lateinit var direct: HikariDataSource
    private lateinit var writer: DocumentStore
    private val opened = ArrayList<AutoCloseable>()

    @BeforeEach fun open() {
        Db.exec("drop schema if exists spike_daemon_node cascade")
        direct = Trips.pool()
        writer = Trips.store("spike_daemon_node", direct)
        writer.storage.applyAllConfiguredChangesToDatabase()
    }

    @AfterEach fun close() { opened.asReversed().forEach { it.close() }; writer.close(); direct.close() }

    private fun lastSequence(): Long = Db.scalarLong("select last_value from spike_daemon_node.mt_events_sequence")
    private fun consistent() = Consistency.check("spike_daemon_node", lastSequence())

    /** A process of its own as far as the database can tell: a proxy, a pool, a store and a daemon. */
    private inner class Process(mode: DaemonMode, options: AsyncOptions = AsyncOptions().batchSize(50)) : AutoCloseable {
        val proxy = PostgresProxy(Db.directPort)
        val pool = Trips.pool(proxy.port)
        val store = Trips.store("spike_daemon_node", pool)
        val node = Trips.node(store, Trips.settings(mode), options)

        init { opened += this }

        override fun close() { node.close(); store.close(); pool.close(); proxy.close() }
    }

    private fun Process.caughtUp(what: String) = await(what, Duration.ofSeconds(40)) { node.shard.position == lastSequence() }

    @Test fun solo_needs_no_lock_and_catches_up() {
        val solo = Process(DaemonMode.SOLO)
        Trips.append(writer, 40)
        solo.node.start()
        solo.caughtUp("the node")
        consistent()
        assertEquals(0, Db.scalarLong("select count(*) from pg_locks where locktype = 'advisory' and objid = ?", lockId()))
    }

    private fun lockId() = DaemonNode.lockIdOf("spike_daemon_node", Trips.SHARD, Trips.settings()).toLong()

    @Test fun of_two_nodes_one_leads_and_the_other_takes_over_when_it_ends() {
        val first = Process(DaemonMode.HOT_COLD)
        val second = Process(DaemonMode.HOT_COLD)
        Trips.append(writer, 30)
        first.node.start()
        first.caughtUp("the first node")
        second.node.start()
        Thread.sleep(500)
        assertTrue(first.node.leads)
        assertFalse(second.node.leads)
        assertEquals(0, second.node.shard.runs)

        first.node.close()
        Trips.append(writer, 30)
        second.caughtUp("the second node")
        assertTrue(second.node.leads)
        consistent()
    }

    @Test fun a_leader_that_loses_its_connections_stops_and_the_other_takes_over() {
        val first = Process(DaemonMode.HOT_COLD)
        val second = Process(DaemonMode.HOT_COLD)
        first.node.start()
        await("the first node to lead") { first.node.leads }
        second.node.start()
        Trips.append(writer, 30)
        first.caughtUp("the first node")

        first.proxy.goAway()
        Trips.append(writer, 30)
        second.caughtUp("the second node")
        await("the first node to notice") { !first.node.leads }
        val stoppedAt = first.node.shard.pages

        // the network is back, and the lock is not: the first node writes nothing
        first.proxy.restore()
        Trips.append(writer, 30)
        second.caughtUp("the second node, again")
        assertFalse(first.node.leads)
        assertEquals(stoppedAt, first.node.shard.pages)
        consistent()

        second.node.close()
        Trips.append(writer, 30)
        first.caughtUp("the first node, leading again")
        consistent()
    }

    @Test fun a_cut_connection_while_loading_costs_a_run() {
        val solo = Process(DaemonMode.SOLO)
        solo.proxy.cutNext(Fault.BEFORE, skip = 2) { it.contains("stream_type") }
        Trips.append(writer, 100)
        solo.node.start()
        solo.caughtUp("the node")
        assertEquals(1, solo.proxy.cuts.get())
        consistent()
    }

    @Test fun a_cut_connection_while_the_page_is_written_is_retried_and_applied_once() {
        val solo = Process(DaemonMode.SOLO)
        solo.proxy.cutNext(Fault.BEFORE, skip = 1) { it.contains("last_seq_id = ?") || it.contains("set last_seq_id = $") }
        Trips.append(writer, 100)
        solo.node.start()
        solo.caughtUp("the node")
        assertEquals(1, solo.proxy.cuts.get())
        consistent()
    }

    @Test fun a_commit_that_never_arrives_is_not_a_page() = commitCut(Fault.BEFORE)

    @Test fun a_commit_whose_answer_is_lost_is_not_applied_twice() = commitCut(Fault.ANSWER_LOST)

    private fun commitCut(fault: Fault) {
        val solo = Process(DaemonMode.SOLO)
        solo.proxy.cutNextCommit(fault, skip = 2)
        Trips.append(writer, 100)
        solo.node.start()
        solo.caughtUp("the node")
        assertEquals(1, solo.proxy.cuts.get())
        assertTrue(solo.node.shard.lastFailure is ProjectionShard.UnknownCommit, "${solo.node.shard.lastFailure}")
        assertEquals(2, solo.node.shard.runs)
        consistent()
    }

    @Test fun a_database_that_goes_away_and_comes_back() {
        val leader = Process(DaemonMode.HOT_COLD)
        leader.node.start()
        Trips.append(writer, 50)
        leader.caughtUp("the node")
        repeat(3) {
            leader.proxy.goAway()
            Trips.append(writer, 50)
            Thread.sleep(700)
            leader.proxy.restore()
            leader.caughtUp("the node after outage $it")
            consistent()
        }
    }

    @Test fun connections_cut_all_the_time_only_cost_time() {
        val leader = Process(DaemonMode.HOT_COLD, AsyncOptions().batchSize(20))
        leader.node.start()
        val cutter = Thread.ofVirtual().start { repeat(25) { Thread.sleep(60); leader.proxy.cutAll() } }
        repeat(20) { Trips.append(writer, 20) }
        cutter.join()
        leader.caughtUp("the node")
        consistent()
    }

    /** The server itself goes away: `57P01` on open connections, then `57P03` or no answer until it is back. */
    @Tag("disruptive")
    @Test fun a_server_that_restarts() {
        val leader = Process(DaemonMode.HOT_COLD)
        leader.node.start()
        Trips.append(writer, 50)
        leader.caughtUp("the node")
        Db.docker("restart", "-t", "2", Db.container)
        await("the server", Duration.ofSeconds(60)) { runCatching { Db.scalarLong("select 1") == 1L }.getOrDefault(false) }
        Trips.append(writer, 50)
        leader.caughtUp("the node after the restart")
        await("the lock again") { leader.node.leads }
        consistent()
    }
}
