package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceGuidFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.aggregateStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

// ---- Live aggregation events and aggregate ----

data class TrailStarted(val name: String)

data class MilesWalked(val miles: Int)

class TrailAbandoned

/**
 * Folded on read only, never registered as a snapshot, so the suite exercises the store's live aggregation path
 * rather than a persisted document.
 *
 * `apply(TrailAbandoned)` returns null, which is how the stores spell "this aggregate is deleted as of this event".
 * That is what gives `aggregateStreamToLastKnown` something to walk back from.
 */
class ComplianceTrail {
    var id: UUID = UUID(0L, 0L)
    var name: String = ""
    var miles: Int = 0

    fun apply(e: MilesWalked) { miles += e.miles }

    @Suppress("UNUSED_PARAMETER")
    fun apply(e: TrailAbandoned): ComplianceTrail? = null

    companion object {
        @JvmStatic
        fun create(e: TrailStarted): ComplianceTrail = ComplianceTrail().also { it.name = e.name }
    }
}

/**
 * Live aggregation, folding a stream on read with nothing persisted, through `aggregateStream`: JasperFx.Events
 * ComplianceTests' `Suites/LiveAggregationCompliance.cs` at JasperFx 3.35.0.
 *
 * Nothing is registered here on purpose: folding an unregistered type is the common ground of the stores. The C#
 * configuration names the schema `compliance_live_aggregation` and registers the event types, so the suite runs on
 * the default Guid store.
 *
 * The facts that bound the fold by a version or a time, and `aggregateStreamToLastKnown`, wait for their nodes.
 */
class LiveAggregationCompliance : EventStoreComplianceSuite<ComplianceGuidFixture>(ComplianceGuidFixture::class.java) {
    private fun aTrail(vararg events: Any): UUID {
        val streamId = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(ComplianceTrail::class.java, streamId, *events)
            session.saveChanges()
        }
        return streamId
    }

    @Test
    fun aggregate_stream_folds_every_event() {
        val streamId = aTrail(TrailStarted("Pennine Way"), MilesWalked(12), MilesWalked(9))

        val session = openSession()
        val trail = shouldNotBeNull(session.events.aggregateStream<ComplianceTrail>(streamId))

        assertEquals("Pennine Way", trail.name)
        assertEquals(21, trail.miles)
    }

    @Test
    fun aggregate_stream_for_an_unknown_stream_is_null() {
        val session = openSession()
        val trail = session.events.aggregateStream<ComplianceTrail>(UUID.randomUUID())

        assertNull(trail)
    }

    @Test
    fun aggregate_stream_is_null_once_the_fold_deletes_the_aggregate() {
        val streamId = aTrail(TrailStarted("Pennine Way"), MilesWalked(12), TrailAbandoned())

        val session = openSession()
        val trail = session.events.aggregateStream<ComplianceTrail>(streamId)

        assertNull(trail)
    }
}
