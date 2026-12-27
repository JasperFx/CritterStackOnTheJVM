package net.jasperfx.spikes.daemon

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.time.Duration

/**
 * Point 1 of #53. After Marten's `HighWaterDetector` tests (`high_water_advance_contract_tests`, `HighWaterAgentTests`):
 * the mark never passes an event that may still commit, and does pass a number nobody will ever write.
 */
class HighWaterTests {
    private lateinit var pool: HikariDataSource
    private lateinit var store: DocumentStore
    private val settings = Trips.settings()

    @BeforeEach fun open() {
        Db.exec("drop schema if exists spike_daemon_high_water cascade")
        pool = Trips.pool()
        store = Trips.store("spike_daemon_high_water", pool)
        store.storage.applyAllConfiguredChangesToDatabase()
    }

    @AfterEach fun close() { store.close(); pool.close() }

    private fun detector() = MartenHighWaterDetector(pool, Identifier.of("spike_daemon_high_water"), settings, listOf(Trips.SHARD))

    private fun row(name: String): Long =
        Db.scalarLong("select coalesce((select last_seq_id from spike_daemon_high_water.mt_event_progression where name = ?), -1)", name)

    private fun lastSequence(): Long = Db.scalarLong("select last_value from spike_daemon_high_water.mt_events_sequence")

    /** Draws a sequence number in a transaction of its own that stays open. */
    private fun reserve(): Connection = Db.connect().also {
        it.autoCommit = false
        Db.execOn(it, "select nextval('spike_daemon_high_water.mt_events_sequence')")
    }

    @Test fun an_empty_store_is_at_zero() {
        val statistics = detector().detect()
        assertEquals(0, statistics.currentMark())
        assertEquals(0, detector().detectInSafeZone().currentMark())
        assertEquals(-1, row("HighWaterMark"))
    }

    @Test fun committed_events_are_reached_and_the_mark_is_stored() {
        Trips.append(store, 5)
        val statistics = detector().detect()
        assertTrue(statistics.hasChanged())
        assertEquals(lastSequence(), statistics.currentMark())
        assertEquals(lastSequence(), row("HighWaterMark"))
        assertFalse(detector().detect().hasChanged())
    }

    @Test fun the_mark_holds_below_a_number_that_is_still_open_and_passes_it_once_it_commits() {
        Trips.append(store, 1)
        val before = lastSequence()
        val detector = detector()
        detector.detect()

        // an append that has written its event and not committed
        val other = pool.connection
        try {
            other.autoCommit = false
            Db.execOn(other, "insert into spike_daemon_high_water.mt_streams (id, type, version, tenant_id) values (gen_random_uuid(), 'trip', 1, '*DEFAULT*')")
            Db.execOn(
                other,
                "insert into spike_daemon_high_water.mt_events (seq_id, id, stream_id, version, data, type, tenant_id, timestamp) " +
                    "select nextval('spike_daemon_high_water.mt_events_sequence'), gen_random_uuid(), id, 1, '{\"day\": 1}', 'trip_started', '*DEFAULT*', now() " +
                    "from spike_daemon_high_water.mt_streams where version = 1 limit 1",
            )
            Trips.append(store, 3)

            assertEquals(before, detector.detect().currentMark())
            assertEquals(before, row("HighWaterStuckGap"))
            Thread.sleep(settings.staleSequenceThreshold().toMillis() + 100)
            // stale, and still held: the transaction that drew the number is alive
            assertEquals(before, detector.detectInSafeZone().currentMark())
            assertTrue(detector.lastLiveness!!.indicatesLiveReserver)

            other.commit()
        } finally {
            other.close()
        }
        assertEquals(lastSequence(), detector.detect().currentMark())
        assertEquals(0, Db.scalarLong("select count(*) from spike_daemon_high_water.mt_high_water_skips"))
    }

    @Test fun a_number_that_was_rolled_back_is_passed_after_the_threshold_and_recorded() {
        Trips.append(store, 1)
        val before = lastSequence()
        val detector = detector()
        detector.detect()
        reserve().use { it.rollback() }
        reserve().use { it.rollback() }
        Trips.append(store, 1)

        assertEquals(before, detector.detect().currentMark())
        assertEquals(before, detector.detectInSafeZone().currentMark()) // too early
        Thread.sleep(settings.staleSequenceThreshold().toMillis() + 100)
        val skipped = detector.detectInSafeZone()
        assertEquals(lastSequence(), skipped.currentMark())
        assertTrue(skipped.includesSkipping())
        assertFalse(detector.lastLiveness!!.indicatesLiveReserver)
        assertEquals(
            1,
            Db.scalarLong(
                "select count(*) from spike_daemon_high_water.mt_high_water_skips where starting_sequence = ? and ending_sequence = ? and reason = 'Proven' and gaps = array[?, ?]::bigint[]",
                before, lastSequence(), before + 1, before + 2,
            ),
        )
    }

    @Test fun a_daemon_lock_held_in_an_open_transaction_does_not_hold_the_mark() {
        val detector = detector()
        val lockId = DaemonNode.lockIdOf("spike_daemon_high_water", Trips.SHARD, settings)
        Db.connect().use { leader ->
            leader.autoCommit = false
            Db.execOn(leader, "select pg_try_advisory_xact_lock(?)", lockId.toLong())
            reserve().use { it.rollback() }
            Trips.append(store, 1)
            detector.detect()
            Thread.sleep(settings.staleSequenceThreshold().toMillis() + 100)
            assertEquals(lastSequence(), detector.detectInSafeZone().currentMark())
            leader.rollback()
        }
    }

    @Test fun the_agent_follows_the_appends_and_steps_over_a_dead_gap() {
        val mark = HighWaterMark()
        HighWaterAgent(detector(), settings, mark).use { agent ->
            agent.start()
            Trips.append(store, 20)
            await("the first events") { mark.current == lastSequence() }
            reserve().use { it.rollback() }
            Trips.append(store, 20)
            await("the events above the gap") { mark.current == lastSequence() }
            assertEquals(null, agent.lastFailure)
        }
        assertEquals(1, Db.scalarLong("select count(*) from spike_daemon_high_water.mt_high_water_skips"))
    }

    @Test fun an_agent_whose_read_hangs_is_interrupted_and_reads_again() {
        PostgresProxy(Db.directPort).use { proxy ->
            Trips.pool(proxy.port, extra = mapOf("socketTimeout" to "0")).use { slow ->
                val mark = HighWaterMark()
                val detector = MartenHighWaterDetector(slow, Identifier.of("spike_daemon_high_water"), settings, listOf(Trips.SHARD))
                HighWaterAgent(detector, settings, mark).use { agent ->
                    agent.start()
                    Trips.append(store, 1)
                    await("the first events") { mark.current == lastSequence() }
                    proxy.stallOpenConnections()
                    Trips.append(store, 1)
                    Thread.sleep(300)
                    assertTrue(mark.current < lastSequence())
                    await("the agent after the stall") {
                        agent.restartIfStalled(Duration.ofMillis(200))
                        mark.current == lastSequence()
                    }
                    assertTrue(agent.restarts > 0)
                }
            }
        }
    }

    @Test fun the_store_has_everything_the_detection_reads() {
        for (name in listOf("mt_event_progression", "mt_high_water_skips", "mt_events_sequence")) {
            assertTrue(StoreTesting.relationExists(pool, "spike_daemon_high_water", name), name)
        }
    }
}
