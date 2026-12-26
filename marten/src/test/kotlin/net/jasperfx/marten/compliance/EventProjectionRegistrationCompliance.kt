package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import net.jasperfx.marten.events.EventProjection
import net.jasperfx.marten.events.ProjectionOperations
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.projections.ProjectionLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Document type written by an event projection but never registered with the store (marten#4166). */
class AuditRecord(
    var id: UUID = UUID(0L, 0L),
    var streamId: UUID = UUID(0L, 0L),
    var eventType: String = "",
    var timestamp: Instant = Instant.EPOCH,
)

class AuditableEvent(var description: String = "")

/**
 * An event projection with an explicit `apply` override that stores a document. In C# the source generator reads the
 * body and registers [AuditRecord] as a published type. No processor reads a body on the JVM (#7, #29), so the
 * projection says it: `registerPublishedType`.
 *
 * The record id is the stream id rather than a fresh one so the end-to-end test can load it back.
 */
class AuditRecordProjection : EventProjection() {
    init {
        registerPublishedType(AuditRecord::class.java)
    }

    override fun apply(operations: ProjectionOperations, event: EventEnvelope<*>) {
        if (event.data() is AuditableEvent) {
            operations.store(AuditRecord(event.streamId(), event.streamId(), event.data().javaClass.simpleName, event.timestamp()))
        }
    }
}

/** The declared route to the same registration: a `create` handler, whose document type is a published type. */
class AuditRecordCreatorProjection : EventProjection() {
    init {
        create(AuditableEvent::class.java, AuditRecord::class.java) { AuditRecord(id = UUID.randomUUID(), eventType = "AuditableEvent") }
    }
}

/**
 * Document types used by an event projection are registered without the user declaring them to the store.
 * JasperFx.Events.ComplianceTests' `Suites/EventProjectionRegistrationCompliance.cs` at JasperFx 3.35.0.
 *
 * The facts that ask the store to describe itself (`usage_…`) wait for `diagnostics-explorer`, which builds the
 * description; what each registered projection publishes is asserted on the store's options in
 * `ProjectionRegistrationTests`.
 */
class EventProjectionRegistrationCompliance :
    EventStoreComplianceSuite<ComplianceProjectionRegistrationFixture>(ComplianceProjectionRegistrationFixture::class.java) {

    @Test
    fun explicit_apply_async_projection_publishes_the_stored_document_type() {
        assertTrue(AuditRecord::class.java in AuditRecordProjection().publishedTypes())
    }

    @Test
    fun conventional_create_projection_publishes_its_return_type() {
        assertTrue(AuditRecord::class.java in AuditRecordCreatorProjection().publishedTypes(),
            "AuditRecord is the document type of the create handler")
    }

    @Test
    fun unregistered_document_type_is_persisted_end_to_end() {
        // The assertion the registration checks above are a proxy for: the store has real storage for AuditRecord,
        // and the inline projection can write to it.
        val session = openSession()
        val streamId = UUID.randomUUID()
        session.events.startStream(streamId, AuditableEvent("created"))
        session.saveChanges()

        val record = shouldNotBeNull(session.load(AuditRecord::class.java, streamId))
        assertEquals(streamId, record.streamId)
        assertEquals("AuditableEvent", record.eventType)
    }
}

/**
 * `EventProjectionRegistrationCompliance`'s configuration, in the schema `compliance_projection_registration`. Only
 * the `apply` projection is registered: with both, two projections would race to write an [AuditRecord] for the same
 * event.
 */
class ComplianceProjectionRegistrationFixture : StoreFixture("compliance_projection_registration") {
    override fun configure(options: StoreOptions.Builder) {
        options.projections { it.add(AuditRecordProjection(), ProjectionLifecycle.INLINE) }
    }
}
