package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceStreamReadsFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

// ---- Stream read events ----

data class ExpeditionPlanned(val destination: String = "")

data class SuppliesLoaded(val crates: Int = 0)

data class CampMade(val place: String = "")

class ExpeditionFinished

/**
 * The read side of the event store (`fetchStream` with its version, `fromVersion` and timestamp bounds,
 * `fetchStreamState`, and the single-event `load`): JasperFx.Events.ComplianceTests' `Suites/StreamReadCompliance.cs`
 * at JasperFx 3.35.0.
 *
 * The aggregate-folding calls (`aggregateStream`) are left to the live aggregation suite; this one is about the raw
 * events and the stream metadata a store hands back.
 *
 * The time-travel fact derives its cut-off from the *stored* event timestamps rather than the test host's clock: a
 * store is free to stamp events on the server. It also picks a point strictly between two events, so the suite does
 * not pin whether a store's timestamp filter is inclusive or exclusive (`EventStreamReadTests` pins Marten's).
 */
class StreamReadCompliance : EventStoreComplianceSuite<ComplianceStreamReadsFixture>(ComplianceStreamReadsFixture::class.java) {
    private fun aStreamOfFour(): UUID {
        val streamId = UUID.randomUUID()

        openSession().use { session ->
            session.events.startStream(streamId, ExpeditionPlanned("The North"), SuppliesLoaded(12), CampMade("Base Camp"), ExpeditionFinished())
            session.saveChanges()
        }

        return streamId
    }

    @Test
    fun fetch_stream_returns_every_event_in_order() {
        val streamId = aStreamOfFour()

        val session = openSession()
        val events = session.events.fetchStream(streamId)

        assertEquals(4, events.size)
        assertEquals(listOf(1L, 2L, 3L, 4L), events.map { it.version() })
        assertEquals(
            listOf<Class<*>>(ExpeditionPlanned::class.java, SuppliesLoaded::class.java, CampMade::class.java, ExpeditionFinished::class.java),
            events.map { it.data()!!.javaClass },
        )

        for (event in events) assertEquals(streamId, event.streamId())

        // Sequence is store-global and monotonic, unlike the per-stream version.
        assertEquals(events.map { it.sequence() }.sorted(), events.map { it.sequence() })
        assertEquals(store.events.registry.eventMappingFor(ExpeditionPlanned::class.java).eventTypeName(), events[0].eventTypeName())
    }

    @Test
    fun fetch_stream_bounded_by_version() {
        val streamId = aStreamOfFour()

        val session = openSession()
        val events = session.events.fetchStream(streamId, 2)

        assertEquals(2, events.size)
        assertEquals(listOf(1L, 2L), events.map { it.version() })
    }

    @Test
    fun fetch_stream_from_a_starting_version() {
        val streamId = aStreamOfFour()

        val session = openSession()
        val events = session.events.fetchStream(streamId, fromVersion = 3)

        assertEquals(listOf(3L, 4L), events.map { it.version() })
    }

    @Test
    fun fetch_stream_within_a_version_window() {
        val streamId = aStreamOfFour()

        val session = openSession()
        val events = session.events.fetchStream(streamId, 3, fromVersion = 2)

        assertEquals(listOf(2L, 3L), events.map { it.version() })
    }

    @Test
    fun fetch_stream_as_of_a_timestamp() {
        val streamId = UUID.randomUUID()

        val session = openSession()
        session.events.startStream(streamId, ExpeditionPlanned("The North"), SuppliesLoaded(12))
        session.saveChanges()

        // A real gap so the two commits cannot land on the same tick.
        Thread.sleep(50)

        session.events.append(streamId, CampMade("Base Camp"), ExpeditionFinished())
        session.saveChanges()

        val all = session.events.fetchStream(streamId)
        assertEquals(4, all.size)

        val lastOfFirstCommit = all[1].timestamp()
        val firstOfSecondCommit = all[2].timestamp()
        assertTrue(firstOfSecondCommit.isAfter(lastOfFirstCommit))

        // Strictly between the two commits, so inclusive-vs-exclusive filtering is not pinned here.
        val cutoff = lastOfFirstCommit.plus(Duration.between(lastOfFirstCommit, firstOfSecondCommit).dividedBy(2))

        val asOf = session.events.fetchStream(streamId, timestamp = cutoff)

        assertEquals(listOf(1L, 2L), asOf.map { it.version() })
    }

    @Test
    fun fetch_stream_for_an_unknown_stream_is_empty() {
        val session = openSession()
        val events = session.events.fetchStream(UUID.randomUUID())

        assertTrue(events.isEmpty())
    }

    @Test
    fun fetch_stream_state_reports_version_and_timestamps() {
        val streamId = aStreamOfFour()

        val session = openSession()
        val state = shouldNotBeNull(session.events.fetchStreamState(streamId))

        assertEquals(streamId, state.id())
        assertEquals(4L, state.version())
        assertNotNull(state.created())
        assertNotNull(state.lastTimestamp())
        assertTrue(!state.lastTimestamp().isBefore(state.created()))
    }

    @Test
    fun fetch_stream_state_for_an_unknown_stream_is_null() {
        val session = openSession()
        val state = session.events.fetchStreamState(UUID.randomUUID())

        assertNull(state)
    }

    @Test
    fun stream_state_carries_the_aggregate_type_when_the_stream_was_typed() {
        val streamId = UUID.randomUUID()

        val session = openSession()
        session.events.startStream(ComplianceAccount::class.java, streamId, AccountOpened("Hilda"))
        session.saveChanges()

        val state = shouldNotBeNull(session.events.fetchStreamState(streamId))

        assertEquals(ComplianceAccount::class.java, state.aggregateType())
    }

    @Test
    fun load_a_single_event_typed_and_untyped() {
        val streamId = aStreamOfFour()

        val session = openSession()
        val events = session.events.fetchStream(streamId)
        val second = events[1]

        val typed = shouldNotBeNull(session.events.load(SuppliesLoaded::class.java, second.id()))
        assertEquals(12, typed.data().crates)
        assertEquals(2L, typed.version())
        assertEquals(streamId, typed.streamId())

        val untyped = shouldNotBeNull(session.events.load(second.id()))
        assertEquals(second.id(), untyped.id())
        assertEquals(SuppliesLoaded::class.java, untyped.data()!!.javaClass)
    }

    @Test
    fun load_an_unknown_event_returns_null() {
        val session = openSession()

        val untyped = session.events.load(UUID.randomUUID())
        assertNull(untyped)
    }
}
