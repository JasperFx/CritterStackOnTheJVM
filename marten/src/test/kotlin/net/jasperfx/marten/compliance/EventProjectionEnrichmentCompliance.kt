package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.EventProjection
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.ProjectionSession
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

// ---- Enrichment events and documents ----

class EnrichmentTaskAssigned(var taskId: UUID = UUID(0L, 0L), var userId: UUID = UUID(0L, 0L), var userName: String? = null)

class EnrichmentLookupAssigned(var taskId: UUID = UUID(0L, 0L), var userId: UUID = UUID(0L, 0L), var userName: String? = null)

class EnrichmentPing(var taskId: UUID = UUID(0L, 0L))

class EnrichmentTaskSummary(var id: UUID = UUID(0L, 0L), var assignedUserName: String? = null)

class EnrichmentLookupSummary(var id: UUID = UUID(0L, 0L), var assignedUserName: String? = null)

class EnrichmentUser(var id: UUID = UUID(0L, 0L), var name: String = "")

// ---- Enrichment projections ----

/**
 * Enrichment with no external reads: mutates the event data in place before the projection sees it, which is the
 * minimum contract: the handler observes the enriched value, not the raw one.
 */
class SimpleEnrichmentProjection : EventProjection() {
    init {
        project(EnrichmentTaskAssigned::class.java) { e, ops -> ops.store(EnrichmentTaskSummary(e.taskId, e.userName)) }
    }

    override fun enrichEvents(session: ProjectionSession, events: List<EventEnvelope<*>>) {
        for (e in events) (e.data() as? EnrichmentTaskAssigned)?.userName = "Enriched User"
    }
}

/** The reason enrichment takes a session at all: the hook can read persisted documents before the projection runs. */
class DbLookupEnrichmentProjection : EventProjection() {
    init {
        project(EnrichmentLookupAssigned::class.java) { e, ops -> ops.store(EnrichmentLookupSummary(e.taskId, e.userName)) }
    }

    override fun enrichEvents(session: ProjectionSession, events: List<EventEnvelope<*>>) {
        val assigned = events.mapNotNull { it.data() as? EnrichmentLookupAssigned }
        for ((userId, theirs) in assigned.groupBy { it.userId }) {
            val user = session.load(EnrichmentUser::class.java, userId) ?: continue
            for (e in theirs) e.userName = user.name
        }
    }
}

/**
 * Records the order in which the store calls enrichment versus projection. C# keeps the list in a static, because its
 * configuration is a static delegate; here the fixture holds the projection, and a fact clears the list first.
 */
class EnrichmentCallOrderProjection : EventProjection() {
    val callOrder: MutableList<String> = ArrayList()

    init {
        project(EnrichmentPing::class.java) { _, _ -> callOrder.add("Apply:EnrichmentPing") }
    }

    override fun enrichEvents(session: ProjectionSession, events: List<EventEnvelope<*>>) {
        if (events.any { it.data() is EnrichmentPing }) callOrder.add("enrichEvents")
    }
}

/**
 * `enrichEvents` runs before an inline event projection applies the same batch, and can read from the store while it
 * does. JasperFx.Events.ComplianceTests' `Suites/EventProjectionEnrichmentCompliance.cs` at JasperFx 3.35.0.
 *
 * Each projection owns its own event and document type on purpose: all three are registered against one store, and
 * two projections writing a summary for the same id would just overwrite each other.
 */
class EventProjectionEnrichmentCompliance :
    EventStoreComplianceSuite<ComplianceEnrichmentFixture>(ComplianceEnrichmentFixture::class.java) {

    @Test
    fun enrichment_sets_data_before_apply_inline() {
        val session = openSession()
        val taskId = UUID.randomUUID()
        session.events.startStream(taskId, EnrichmentTaskAssigned(taskId, UUID.randomUUID()))
        session.saveChanges()

        val summary = shouldNotBeNull(session.load(EnrichmentTaskSummary::class.java, taskId))

        // The raw event carries a null user name. Anything else means enrichment ran first.
        assertEquals("Enriched User", summary.assignedUserName)
    }

    @Test
    fun enrichment_can_read_documents_from_the_store() {
        val userId = UUID.randomUUID()
        openSession().use { seeding ->
            seeding.store(EnrichmentUser(userId, "Alice Smith"))
            seeding.saveChanges()
        }

        val session = openSession()
        val taskId = UUID.randomUUID()
        session.events.startStream(taskId, EnrichmentLookupAssigned(taskId, userId))
        session.saveChanges()

        val summary = shouldNotBeNull(session.load(EnrichmentLookupSummary::class.java, taskId))
        assertEquals("Alice Smith", summary.assignedUserName)
    }

    @Test
    fun enrichment_is_called_before_apply() {
        fixture.callOrder.callOrder.clear()

        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, EnrichmentPing(streamId))
        session.saveChanges()

        assertEquals(listOf("enrichEvents", "Apply:EnrichmentPing"), fixture.callOrder.callOrder)
    }
}

/** `EventProjectionEnrichmentCompliance`'s configuration, in the schema `compliance_enrichment`. */
class ComplianceEnrichmentFixture : StoreFixture("compliance_enrichment") {
    val callOrder = EnrichmentCallOrderProjection()

    override fun configure(options: StoreOptions.Builder) {
        options.projections {
            it.add(SimpleEnrichmentProjection(), ProjectionLifecycle.INLINE)
            it.add(DbLookupEnrichmentProjection(), ProjectionLifecycle.INLINE)
            it.add(callOrder, ProjectionLifecycle.INLINE)
        }
    }
}
