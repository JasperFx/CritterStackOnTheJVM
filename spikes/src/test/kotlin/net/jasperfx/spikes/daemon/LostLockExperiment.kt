package net.jasperfx.spikes.daemon

import net.jasperfx.events.daemon.DaemonMode
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.postgresql.PGConnection
import java.io.File
import java.time.Duration
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** How long a leader does not know that it lost its lock: weasel's probe, and a read that waits for the server. */
class LostLockExperiment {
    @Test fun how_soon_a_lost_lock_is_noticed() {
        Db.exec("drop schema if exists spike_daemon_lock cascade")
        val rounds = 20
        val lockId = DaemonNode.lockIdOf("spike_daemon_lock", Trips.SHARD, Trips.settings()).toLong()
        val probed = ArrayList<Double>()
        Trips.pool().use { pool ->
            Trips.store("spike_daemon_lock", pool).use { store ->
                store.storage.applyAllConfiguredChangesToDatabase()
                repeat(rounds) { n ->
                    // a coordinator that asks rarely, so that only the lock's own monitor notices
                    Trips.node(store, Trips.settings(DaemonMode.HOT_COLD).leadershipPollingTime(60_000)).use { node ->
                        node.start()
                        await("the lock") { node.leads }
                        Thread.sleep(37L * (n % 14)) // anywhere between two probes
                        val pid = Db.scalarLong("select pid from pg_locks where locktype = 'advisory' and granted and objid = ?", lockId)
                        Db.exec("select pg_terminate_backend(?)", pid.toInt())
                        val started = System.nanoTime()
                        await("the notice") { !node.leads }
                        probed += (System.nanoTime() - started) / 1e6
                    }
                }
            }
        }

        val waited = ArrayList<Double>()
        repeat(rounds) {
            Db.connect().use { connection ->
                val pg = connection.unwrap(PGConnection::class.java)
                val noticed = AtomicLong()
                val reader = Thread.ofVirtual().start {
                    try { while (true) pg.getNotifications(1_000) } catch (_: Exception) { noticed.set(System.nanoTime()) }
                }
                Thread.sleep(50)
                Db.exec("select pg_terminate_backend(?)", pg.backendPID)
                val started = System.nanoTime()
                assertTrue(reader.join(Duration.ofSeconds(5)), "a waiting read ends with the connection")
                waited += (noticed.get() - started) / 1e6
            }
        }

        fun row(name: String, values: List<Double>) =
            values.sorted().let { String.format(Locale.ROOT, "| %s | %.1f | %.1f | %.1f |\n", name, it.first(), it[it.size / 2], it.last()) }
        File(DotnetDaemon.directory, "lost-lock.md").writeText(
            "# From the end of the lock's backend to the leader knowing, in ms ($rounds each)\n\n| | least | median | most |\n|---|---|---|---|\n" +
                row("weasel's probe (`isValid` every 500 ms)", probed) + row("`getNotifications(1000)` in a loop", waited) +
                "\nMeasured from the return of `pg_terminate_backend`, so a notice can come before it (negative). The first is read every 10 ms.\n",
        )
    }
}
