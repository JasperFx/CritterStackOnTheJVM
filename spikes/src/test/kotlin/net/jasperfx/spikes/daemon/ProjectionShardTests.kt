package net.jasperfx.spikes.daemon

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.AgentStatus
import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.DocumentStore
import net.jasperfx.projections.AsyncOptions
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.WireCounter
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Points 2, 3 and 4 of #53: one shard's pages, its back pressure and its end. */
class ProjectionShardTests {
    private lateinit var pool: HikariDataSource
    private lateinit var store: DocumentStore
    private val mark = HighWaterMark()
    private val opened = ArrayList<AutoCloseable>()

    @BeforeEach fun open() {
        Db.exec("drop schema if exists spike_daemon_shard cascade")
        pool = Trips.pool()
        store = Trips.store("spike_daemon_shard", pool)
        store.storage.applyAllConfiguredChangesToDatabase()
    }

    @AfterEach fun close() { opened.asReversed().forEach { it.close() }; store.close(); pool.close() }

    private fun shard(options: AsyncOptions = AsyncOptions(), store: DocumentStore = this.store) =
        Trips.shard(store, mark, options).also { opened += it }

    private fun lastSequence(): Long = Db.scalarLong("select last_value from spike_daemon_shard.mt_events_sequence")

    @Test fun the_documents_are_what_the_events_fold_to() {
        val ids = Trips.append(store, 60)
        val shard = shard(AsyncOptions().batchSize(37))
        shard.start()
        mark.raise(lastSequence())
        await("the shard") { shard.position == lastSequence() }

        // folded here, stream by stream, from the events the projection handles
        val projection = TripProjection()
        store.querySession().use { session ->
            for (id in ids) {
                @Suppress("UNCHECKED_CAST")
                val live = session.events.fetchStream(id).filter { it.data() is TripEvent }
                    .fold(null as Trip?) { trip, event -> projection.evolve(trip, id, event as EventEnvelope<out TripEvent>) }
                val stored = session.load(Trip::class.java, id)
                assertEquals(live?.let { listOf(it.traveled, it.legs, it.active, it.startedOn, it.endedOn) }, stored?.let { listOf(it.traveled, it.legs, it.active, it.startedOn, it.endedOn) })
            }
        }
        Consistency.check("spike_daemon_shard", lastSequence())
        assertEquals(55, Db.scalarLong("select count(*) from spike_daemon_shard.mt_doc_trip")) // five were aborted
    }

    @Test fun a_shard_goes_on_where_the_last_one_stopped() {
        val ids = Trips.append(store, 20)
        shard().run { start(); mark.raise(lastSequence()); await("the first shard") { position == lastSequence() }; assertTrue(stopAndDrain()) }
        val first = lastSequence()
        store.lightweightSession().use { it.events.append(ids[0], TripTraveled(100.0)); it.saveChanges() }

        val second = shard()
        second.start()
        await("the second shard to read its row") { second.position == first }
        mark.raise(lastSequence())
        await("the second shard") { second.position == lastSequence() }
        assertEquals(1, second.pages)
        Consistency.check("spike_daemon_shard", lastSequence())
        store.querySession().use { assertEquals(109.0, it.load(Trip::class.java, ids[0])!!.traveled) }
    }

    @Test fun events_the_projection_does_not_handle_move_the_row_and_nothing_else() {
        store.lightweightSession().use { it.events.startStream(UUID.randomUUID(), TripNoted("a"), TripNoted("b")); it.saveChanges() }
        val shard = shard()
        shard.start()
        mark.raise(lastSequence())
        await("the shard") { shard.position == lastSequence() }
        Consistency.check("spike_daemon_shard", lastSequence())
        assertEquals(0, Db.scalarLong("select count(*) from spike_daemon_shard.mt_doc_trip"))
    }

    @Test fun a_stream_that_is_ahead_of_its_page_is_still_written() {
        // the page ends inside each stream, and the stream's last event is one the projection does not handle
        val id = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(id, TripStarted(1), TripTraveled(1.0), TripTraveled(2.0), TripTraveled(3.0), TripNoted("last"))
            session.saveChanges()
        }
        val shard = shard(AsyncOptions().batchSize(2))
        shard.start()
        mark.raise(lastSequence())
        await("the shard") { shard.position == lastSequence() }
        store.querySession().use { session ->
            val trip = session.load(Trip::class.java, id)!!
            assertEquals(3, trip.legs)
            assertEquals(6.0, trip.traveled)
        }
        assertEquals(4, Db.scalarLong("select mt_version from spike_daemon_shard.mt_doc_trip"))
    }

    @Test fun an_event_marked_as_skipped_is_left_out() {
        val id = Trips.append(store, 1).single()
        Db.exec("update spike_daemon_shard.mt_events set is_skipped = true where type = 'trip_traveled' and version = 2")
        val shard = shard()
        shard.start()
        mark.raise(lastSequence())
        await("the shard") { shard.position == lastSequence() }
        store.querySession().use { assertEquals(2, it.load(Trip::class.java, id)!!.legs) }
    }

    @Test fun a_page_costs_four_round_trips() {
        Trips.append(store, 40)
        val shard = shard(AsyncOptions().batchSize(1000))
        shard.start()
        mark.raise(lastSequence())
        await("the warm-up") { shard.position == lastSequence() }
        val pagesBefore = shard.pages

        Trips.append(store, 40)
        val last = lastSequence() // read here: the counter sees every connection of this process
        WireCounter().use { wire ->
            mark.raise(last)
            await("the page") { shard.position == last }
            assertEquals(1, shard.pages - pagesBefore)
            // the events; the stored documents; begin, progression and documents; commit
            assertEquals(4, wire.syncs.get(), wire.lines.joinToString("\n"))
        }
    }

    @Test fun a_slow_projection_slows_the_loading_and_memory_is_bounded() {
        val slow = object : TripProjection() {
            override fun evolve(snapshot: Trip?, id: UUID, event: EventEnvelope<out TripEvent>): Trip? {
                Thread.sleep(1)
                return super.evolve(snapshot, id, event)
            }
        }
        val slowStore = Trips.store("spike_daemon_shard", pool, slow).also { opened += it }
        Trips.append(slowStore, 300)
        val shard = shard(AsyncOptions().batchSize(50).maximumHopperSize(100), slowStore)
        shard.start()
        mark.raise(lastSequence())
        await("the slow shard", Duration.ofSeconds(60)) { shard.position == lastSequence() }
        // a page is loaded while fewer than MaximumHopperSize sequences are waiting, so one page over it at most
        assertTrue(shard.mostEventsHeld in 51..150, "held ${shard.mostEventsHeld}")
        Consistency.check("spike_daemon_shard", lastSequence())
    }

    /** A projection that waits at its first event until the test lets it go. */
    private inner class Held {
        val reached = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val events = AtomicInteger()
        val store: DocumentStore = Trips.store("spike_daemon_shard", pool, object : TripProjection() {
            override fun evolve(snapshot: Trip?, id: UUID, event: EventEnvelope<out TripEvent>): Trip? {
                events.incrementAndGet()
                reached.countDown()
                gate.await()
                return super.evolve(snapshot, id, event)
            }
        }).also { opened += it }
    }

    @Test fun a_drain_finishes_what_is_loaded_and_loads_no_more() {
        Trips.append(store, 100)
        val held = Held()
        val shard = shard(AsyncOptions().batchSize(50).maximumHopperSize(100), held.store)
        shard.start()
        mark.raise(lastSequence())
        held.reached.await()
        await("two pages loaded") { shard.mostEventsHeld >= 90 }
        val release = Thread.ofVirtual().start { Thread.sleep(200); held.gate.countDown() }
        assertTrue(shard.stopAndDrain(Duration.ofSeconds(10)))
        release.join()
        assertEquals(AgentStatus.STOPPED, shard.status)
        assertEquals(2, shard.pages)
        assertTrue(shard.position < lastSequence())
        Consistency.check("spike_daemon_shard", shard.position)
    }

    @Test fun a_drain_gives_up_at_its_timeout_and_nothing_of_the_page_is_stored() {
        Trips.append(store, 30)
        val held = Held()
        val shard = shard(store = held.store)
        shard.start()
        mark.raise(lastSequence())
        held.reached.await()
        val started = System.nanoTime()
        assertFalse(shard.stopAndDrain(Duration.ofMillis(300)))
        val took = Duration.ofNanos(System.nanoTime() - started)
        assertTrue(took < Duration.ofSeconds(2), "$took")
        Consistency.check("spike_daemon_shard", 0)

        // the same shard starts again, from the row
        held.gate.countDown()
        shard.start()
        await("the shard started again") { shard.position == lastSequence() }
        Consistency.check("spike_daemon_shard", lastSequence())
    }

    @Test fun a_projection_that_throws_pauses_the_shard_and_leaves_the_last_page_as_it_was() {
        val broken = AtomicBoolean(true)
        val failing = Trips.store("spike_daemon_shard", pool, object : TripProjection() {
            override fun evolve(snapshot: Trip?, id: UUID, event: EventEnvelope<out TripEvent>): Trip? {
                if (broken.get() && event.sequence() > 60) throw IllegalStateException("broken")
                return super.evolve(snapshot, id, event)
            }
        }).also { opened += it }
        Trips.append(failing, 40)
        val shard = shard(AsyncOptions().batchSize(25), failing)
        shard.start()
        mark.raise(lastSequence())
        await("the failure") { shard.lastFailure != null }
        assertEquals("broken", shard.lastFailure!!.message)
        Consistency.check("spike_daemon_shard", shard.position)
        assertTrue(shard.position in 25..60)
        broken.set(false)
        await("the shard after the failure") { shard.position == lastSequence() }
        Consistency.check("spike_daemon_shard", lastSequence())
        assertTrue(shard.runs >= 2)
    }

    @Test fun a_row_moved_by_somebody_else_is_a_conflict_and_the_shard_goes_on_from_it() {
        Trips.append(store, 10)
        val first = shard()
        first.start()
        mark.raise(lastSequence())
        await("the first shard") { first.position == lastSequence() }

        // marten#6056's race: another daemon of the same shard takes the next range first
        Trips.append(store, 10)
        val end = lastSequence()
        val otherMark = HighWaterMark()
        Trips.shard(store, otherMark).use { rival ->
            rival.start()
            otherMark.raise(end)
            await("the rival") { rival.position == end }
        }
        Trips.append(store, 10)
        mark.raise(lastSequence())
        await("the shard that lost") { first.position == lastSequence() }
        assertTrue(first.runs >= 2)
        Consistency.check("spike_daemon_shard", lastSequence())
    }
}

/**
 * What must hold whatever happened: the row says [expected], and every document is its stream folded up to exactly
 * that sequence, by arithmetic in the database over the events themselves.
 */
object Consistency {
    fun check(schema: String, expected: Long) {
        val progression = Db.scalarLong(sql(schema, "select coalesce((select last_seq_id from {s}.mt_event_progression where name = 'Trip:All'), 0)"))
        assertEquals(expected, progression, "the progression row")
        val wrong = Db.scalarLong(
            sql(
                schema,
                """
                with projected as (
                  select e.stream_id,
                         max(e.version) as version,
                         count(*) filter (where e.type = 'trip_traveled') as legs,
                         coalesce(sum((e.data ->> 'distance')::numeric) filter (where e.type = 'trip_traveled'), 0) as traveled,
                         bool_or(e.type = 'trip_aborted') as aborted
                    from {s}.mt_events e
                   where e.seq_id <= ? and e.type in ('trip_started', 'trip_traveled', 'trip_ended', 'trip_aborted')
                   group by e.stream_id
                )
                select count(*)
                  from (select * from projected where not aborted) p
                  full join {s}.mt_doc_trip d on d.id = p.stream_id
                 where d.id is null or p.stream_id is null
                    or d.mt_version <> p.version
                    or (d.data ->> 'legs')::int <> p.legs
                    or (d.data ->> 'traveled')::numeric <> p.traveled
                """.trimIndent(),
            ),
            progression,
        )
        assertEquals(0, wrong, "documents that are not their stream up to $progression")
    }

    private fun sql(schema: String, template: String) = template.replace("{s}", net.jasperfx.weasel.Identifier.of(schema).sql)
}
