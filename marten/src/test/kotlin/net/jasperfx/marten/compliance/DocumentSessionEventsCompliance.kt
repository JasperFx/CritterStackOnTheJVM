package net.jasperfx.marten.compliance

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.compliance.fixture.CompliancePendingStreamsFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceWidget
import net.jasperfx.marten.events.EventStoreOperations
import net.jasperfx.marten.events.QueryEventStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The route from a session the consumer opened to that session's event store (jasperfx#669): JasperFx.Events
 * .ComplianceTests' `Suites/DocumentSessionEventsCompliance.cs` at JasperFx 3.35.0.
 *
 * What is under test is the *accessor*, not the event store behind it: appending, stream state, aggregation and
 * the rest are held to a definition by the event compliance suites. So each fact does the least event work that
 * proves the route is real: that it is reachable, that it is the same unit of work as the document session it came
 * from, and that the read tier cannot append.
 *
 * The C# suite exists for a trap C# has: an `Events` property of a product's own type does not implement the
 * contract's member. On the JVM `DocumentSession.events` overrides `QuerySession.events` with a narrower type,
 * which the compiler checks, so the first two facts hold the session as its interface and read the accessor's type.
 *
 * C#'s configuration is the schema `compliance_documents` with string stream keys, the widget and the two kiln
 * events: the configuration of `PendingStreamActionsCompliance`, so this suite runs on that suite's store
 * (`compliance_pending_streams`; the JVM's other document suites share `compliance_documents` with Guid stream ids).
 */
class DocumentSessionEventsCompliance :
    DocumentStorageComplianceSuite<CompliancePendingStreamsFixture>(CompliancePendingStreamsFixture::class.java) {
    override fun beforeTest() {
        store.advanced.clean.deleteAllEventData()
        super.beforeTest()
    }

    @Test
    fun a_writable_session_exposes_the_full_event_store_api() {
        // Held as the contract, never as the implementation's own session type.
        val session: DocumentSession = lightweightSession()

        val events: EventStoreOperations = session.events
        assertNotNull(events)
    }

    @Test
    fun a_query_session_exposes_the_read_only_event_store_api() {
        val session: QuerySession = querySession()

        val events: QueryEventStore = session.events
        assertNotNull(events)
    }

    @Test
    fun appending_through_the_accessor_rides_the_session_unit_of_work() {
        val streamKey = UUID.randomUUID().toString()

        lightweightSession().use { session ->
            session.events.startStream(ComplianceKiln::class.java, streamKey, KilnFired("North Ridge"))

            // The load-bearing half: uncommitted, exactly as a document store() would be. An accessor that wrote
            // straight through would pass every other fact here and still break any consumer that relies on the
            // append and the document write committing together.
            querySession().use { early ->
                assertNull(early.events.fetchStreamState(streamKey))
            }

            session.saveChanges()
        }

        val query = querySession()
        val state = shouldNotBeNull(query.events.fetchStreamState(streamKey))

        assertEquals(1L, state.version())
    }

    @Test
    fun documents_and_events_written_through_one_session_commit_together() {
        val streamKey = UUID.randomUUID().toString()
        val documentId = UUID.randomUUID()

        lightweightSession().use { session ->
            session.store(ComplianceWidget(id = documentId, name = "Nacelle"))
            session.events.startStream(ComplianceKiln::class.java, streamKey, KilnFired("South Ridge"))
            session.saveChanges()
        }

        val query = querySession()

        assertNotNull(query.load(ComplianceWidget::class.java, documentId))
        assertNotNull(query.events.fetchStreamState(streamKey))
    }

    @Test
    fun the_accessor_reads_events_back_from_the_stream_it_appended() {
        val streamKey = UUID.randomUUID().toString()

        lightweightSession().use { session ->
            session.events.startStream(ComplianceKiln::class.java, streamKey, KilnFired("East Ridge"), KilnCooled(120))
            session.saveChanges()
        }

        val query = querySession()
        val events = query.events.fetchStream(streamKey)

        assertEquals(2, events.size)
        assertEquals(listOf<Class<*>>(KilnFired::class.java, KilnCooled::class.java), events.map { it.data()!!.javaClass })
    }
}
