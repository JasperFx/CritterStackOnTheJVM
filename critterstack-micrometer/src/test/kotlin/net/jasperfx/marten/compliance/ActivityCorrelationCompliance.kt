package net.jasperfx.marten.compliance

import io.micrometer.tracing.Span
import net.jasperfx.critterstack.micrometer.TestTracing
import net.jasperfx.critterstack.micrometer.TraceContextCorrelationSource
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

data class ActivityQuestStarted(val name: String)

/**
 * `ActivityCorrelationCompliance`'s configuration: the schema `compliance_activity`, with the correlation and causation
 * ids kept (C#'s `EnableCorrelationTracking`). C# reads the process-wide `Activity.Current`; a JVM store is given its
 * source, here on OpenTelemetry's SDK through Micrometer Tracing.
 */
class ComplianceActivityFixture : StoreFixture("compliance_activity") {
    val tracing: TestTracing = TestTracing.otel()

    override fun configure(options: StoreOptions.Builder) {
        options.correlationSource(TraceContextCorrelationSource(tracing.tracer))
        options.events { events ->
            events.correlationIdEnabled(true).causationIdEnabled(true)
            events.addEventTypes(listOf(ActivityQuestStarted::class.java))
        }
    }

    override fun close() {
        super.close()
        tracing.close()
    }
}

/**
 * Ported from JasperFx.Events.ComplianceTests `ActivityCorrelationCompliance.cs` (JasperFx 3.35.0). It lives in this
 * module and not in marten's tests, because the source of the ids does (#15).
 *
 * Opening a session seeds the correlation id from the current trace's id and the causation id from the current
 * span's parent, so distributed tracing context reaches appended events with no application code. An explicit caller
 * assignment still wins. The seeding happens when the session is opened, which is why every fact opens its session
 * inside the span rather than in a fixture. C#'s `Activity.RootId` is the trace id here and `Activity.ParentId` the
 * parent's `traceparent`, which Micrometer Tracing has no accessor for ([activityParentId]).
 */
class ActivityCorrelationCompliance : StoreContext<ComplianceActivityFixture>(ComplianceActivityFixture::class.java) {
    override fun beforeTest() = store.advanced.clean.deleteAllEventData()

    private fun openSession(): DocumentSession = resources.add(store.lightweightSession())

    /** A started span nested inside another, so the parent id is there and distinguishable from the trace id. */
    private fun inActivityScope(body: (child: Span) -> Unit) =
        fixture.tracing.inSpan("compliance-parent") { fixture.tracing.inSpan("compliance-child") { child -> body(child) } }

    /** `Activity.ParentId`: every span of this fixture is sampled. */
    private fun activityParentId(child: Span): String {
        assertNotNull(child.context().parentId())
        return "00-${child.context().traceId()}-${child.context().parentId()}-01"
    }

    @Test
    fun session_seeds_correlation_and_causation_from_activity() = inActivityScope { child ->
        val session = openSession()

        assertEquals(child.context().traceId(), session.correlationId)
        assertEquals(activityParentId(child), session.causationId)
    }

    @Test
    fun events_appended_in_activity_scope_carry_root_and_parent_ids() {
        val streamId = UUID.randomUUID()
        var traceId: String? = null
        var parentId: String? = null

        inActivityScope { child ->
            traceId = child.context().traceId()
            parentId = activityParentId(child)
            val session = openSession()
            session.events.startStream(streamId, ActivityQuestStarted("Traced Quest"))
            session.saveChanges()
        }

        val events = openSession().events.fetchStream(streamId)

        assertEquals(1, events.size)
        assertNotNull(parentId)
        assertEquals(traceId, events[0].correlationId())
        assertEquals(parentId, events[0].causationId())
    }

    @Test
    fun explicit_caller_value_wins_over_activity() = inActivityScope { child ->
        val session = openSession()
        session.correlationId = "explicit-corr"

        assertEquals("explicit-corr", session.correlationId)
        assertNotEquals(child.context().traceId(), session.correlationId)
    }

    @Test
    fun no_activity_leaves_correlation_null() {
        assertNull(fixture.tracing.tracer.currentSpan())

        val session = openSession()

        assertNull(session.correlationId)
        assertNull(session.causationId)
    }
}
