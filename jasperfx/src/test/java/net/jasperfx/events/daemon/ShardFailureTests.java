package net.jasperfx.events.daemon;

import static org.junit.jupiter.api.Assertions.*;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.Event;
import net.jasperfx.projections.ShardName;
import org.junit.jupiter.api.Test;

/**
 * EventTests/Daemon/ShardFailureTests.cs (JasperFx v3.38.1): the classification and the dead letter
 * correlation. The facts of its regions "the agent surface" and "the tracker snapshot" run a subscription agent
 * and the shard state tracker, which the daemon's nodes port.
 *
 * <p>.NET's {@code AggregateException} has no JVM twin. Several failures of one batch are an exception with the
 * others suppressed on it, which is how the JVM carries them, and the classifier reads those.
 */
class ShardFailureTests {
    private static final Instant NOW = Instant.parse("2026-07-25T12:00:00Z");

    private static Event<AEvent> anEvent() {
        return anEvent(42);
    }

    private static Event<AEvent> anEvent(long sequence) {
        return Event.of(new AEvent())
            .id(UUID.randomUUID())
            .sequence(sequence)
            .version(3)
            .streamId(UUID.randomUUID())
            .tenantId("tenant1")
            .eventTypeName("a_event");
    }

    private static RuntimeException aggregateOf(Throwable... failures) {
        var aggregate = new RuntimeException("One or more errors occurred.");
        for (var failure : failures) aggregate.addSuppressed(failure);
        return aggregate;
    }

    // classification

    @Test
    void classifies_an_apply_event_exception_and_names_the_event() {
        var event = anEvent();

        var failure = ShardFailure.of(new ApplyEventException(event, new ArithmeticException("boom")), NOW);

        assertEquals(ShardFailureCategory.APPLY_EVENT, failure.category());
        assertEquals(NOW, failure.occurredAt());
        assertEquals(ApplyEventException.class.getName(), failure.exceptionType());
        assertEquals(ArithmeticException.class.getName(), failure.rootExceptionType());

        assertNotNull(failure.event());
        assertEquals(42, failure.event().sequence());
        assertEquals(event.id(), failure.event().eventId());
        assertEquals("a_event", failure.event().eventTypeName());
        assertEquals(event.streamId(), failure.event().streamId());
        assertNull(failure.event().streamKey()); // a stream named by a Guid has no key
        assertEquals("tenant1", failure.event().tenantId());
        assertEquals(3L, failure.event().version());
    }

    @Test
    void normalizes_the_unused_half_of_the_stream_identity() {
        var event = anEvent();
        event.streamId(new UUID(0L, 0L));
        event.streamKey("trip-1");

        var failure = ShardFailure.of(new ApplyEventException(event, new RuntimeException("boom")), NOW);

        assertNull(failure.event().streamId());
        assertEquals("trip-1", failure.event().streamKey());
    }

    @Test
    void classifies_a_store_serialization_failure_from_its_own_declared_category() {
        // the store's exception is a class of the store's own: the model reads the category it declares
        var failure = ShardFailure.of(
            new FakeStoreEventFailure(ShardFailureCategory.EVENT_SERIALIZATION, 77, "trip_started",
                new NumberFormatException("unexpected token")), NOW);

        assertEquals(ShardFailureCategory.EVENT_SERIALIZATION, failure.category());
        assertNotNull(failure.event());
        assertEquals(77, failure.event().sequence());
        assertEquals("trip_started", failure.event().eventTypeName());

        // raised before there is an event, so the rest is honestly unknown
        assertNull(failure.event().eventId());
        assertNull(failure.event().streamId());
        assertNull(failure.event().tenantId());
        assertNull(failure.event().version());
    }

    @Test
    void classifies_an_unknown_event_type_separately_from_serialization() {
        var failure = ShardFailure.of(
            new FakeStoreEventFailure(ShardFailureCategory.UNKNOWN_EVENT_TYPE, 9, "trip_ended", null), NOW);

        assertEquals(ShardFailureCategory.UNKNOWN_EVENT_TYPE, failure.category());
        assertEquals(9, failure.event().sequence());
    }

    @Test
    void classifies_an_out_of_order_progression() {
        var failure = ShardFailure.of(new ProgressionProgressOutOfOrderException("Trip", 100, 90), NOW);

        assertEquals(ShardFailureCategory.PROGRESSION_OUT_OF_ORDER, failure.category());
        assertNull(failure.event());
    }

    @Test
    void everything_else_is_other_with_no_event() {
        var failure = ShardFailure.of(new TimeoutException("the database went away"), NOW);

        assertEquals(ShardFailureCategory.OTHER, failure.category());
        assertNull(failure.event());
        assertEquals("the database went away", failure.message());
    }

    @Test
    void finds_the_failing_event_through_a_wrapping_exception() {
        var inner = new ApplyEventException(anEvent(51), new IllegalStateException("nope"));

        var failure = ShardFailure.of(new ShardStopException("Trip:All", inner), NOW);

        assertEquals(ShardFailureCategory.APPLY_EVENT, failure.category());
        assertEquals(51, failure.event().sequence());
        assertEquals(ShardStopException.class.getName(), failure.exceptionType());
        assertEquals(IllegalStateException.class.getName(), failure.rootExceptionType());
    }

    @Test
    void an_aggregate_of_apply_failures_reports_the_lowest_sequence() {
        // several slices of one batch failed, in whatever order they finished. The shard resumes from its last
        // good progress, so the lowest sequence is the event it meets first
        var aggregate = aggregateOf(
            new ApplyEventException(anEvent(90), new RuntimeException("third")),
            new ApplyEventException(anEvent(60), new RuntimeException("first")),
            new ApplyEventException(anEvent(75), new RuntimeException("second")));

        var failure = ShardFailure.of(aggregate, NOW);

        assertEquals(ShardFailureCategory.APPLY_EVENT, failure.category());
        assertEquals(60, failure.event().sequence());
    }

    @Test
    void an_aggregate_with_no_event_failure_still_finds_a_progression_conflict() {
        var aggregate = aggregateOf(
            new TimeoutException("timeout"),
            new ProgressionProgressOutOfOrderException("Trip", 100, 90));

        assertEquals(ShardFailureCategory.PROGRESSION_OUT_OF_ORDER, ShardFailure.of(aggregate, NOW).category());
    }

    @Test
    void detail_is_the_full_exception_text() {
        var ex = new ApplyEventException(anEvent(), new ArithmeticException("boom"));

        var failure = ShardFailure.of(ex, NOW);

        var text = new StringWriter();
        ex.printStackTrace(new PrintWriter(text));
        assertEquals(text.toString(), failure.detail());
        assertEquals(ex.getMessage(), failure.message());
    }

    // dead letter correlation

    @Test
    void a_dead_letter_gets_its_identity_at_construction() {
        var deadLetter = new DeadLetterEvent(anEvent(), new ShardName("Trip"),
            new ApplyEventException(anEvent(), new RuntimeException("boom")));

        assertNotEquals(new UUID(0L, 0L), deadLetter.id());

        var later = new DeadLetterEvent(anEvent(), new ShardName("Trip"),
            new ApplyEventException(anEvent(), new RuntimeException("boom")));
        // ids are in PostgreSQL's order, which is the order of their text
        assertTrue(later.id().toString().compareTo(deadLetter.id().toString()) > 0);
    }

    @Test
    void a_dead_letter_correlates_with_the_failure_for_the_same_event() {
        var shard = new ShardName("Trip");
        var event = anEvent(88);
        var applyError = new ApplyEventException(event, new RuntimeException("boom"));

        var deadLetter = new DeadLetterEvent(event, shard, applyError);
        var failure = ShardFailure.of(applyError, NOW);

        assertTrue(deadLetter.describesSameFailureAs(shard, failure));

        // a different shard, a different event, or a failure with no event at all is no match
        assertFalse(deadLetter.describesSameFailureAs(new ShardName("Other"), failure));
        assertFalse(deadLetter.describesSameFailureAs(shard,
            ShardFailure.of(new ApplyEventException(anEvent(89), new RuntimeException("boom")), NOW)));
        assertFalse(deadLetter.describesSameFailureAs(shard, ShardFailure.of(new TimeoutException("boom"), NOW)));
    }

    @Test
    void an_unknown_tenant_does_not_veto_a_correlation() {
        // a serialization failure is raised before there is an event, so its tenant is unknown, not different
        var shard = new ShardName("Trip");
        var deadLetter = new DeadLetterEvent(anEvent(88), shard,
            new ApplyEventException(anEvent(88), new RuntimeException("boom")));

        var failure = ShardFailure.of(
            new FakeStoreEventFailure(ShardFailureCategory.EVENT_SERIALIZATION, 88, "a_event", null), NOW);

        assertNull(failure.event().tenantId());
        assertTrue(deadLetter.describesSameFailureAs(shard, failure));
    }

    @Test
    void a_different_tenant_on_the_same_sequence_is_not_a_match() {
        // sequences are only unique per tenant where a store partitions its sequence by tenant
        var shard = new ShardName("Trip");
        var event = anEvent(88);
        var deadLetter = new DeadLetterEvent(event, shard, new ApplyEventException(event, new RuntimeException("boom")));

        var otherTenantEvent = anEvent(88);
        otherTenantEvent.tenantId("tenant2");

        assertFalse(deadLetter.describesSameFailureAs(shard,
            ShardFailure.of(new ApplyEventException(otherTenantEvent, new RuntimeException("boom")), NOW)));
    }

    /** Stands in for a store's own deserialization or unknown-event-type exception. */
    private static final class FakeStoreEventFailure extends RuntimeException implements EventFailureContext {
        private final ShardFailureCategory category;
        private final long sequence;
        private final String eventTypeName;

        FakeStoreEventFailure(ShardFailureCategory category, long sequence, String eventTypeName, Throwable cause) {
            super("Failure on sequence " + sequence + " for event type " + eventTypeName, cause);
            this.category = category;
            this.sequence = sequence;
            this.eventTypeName = eventTypeName;
        }

        @Override public ShardFailureCategory category() { return category; }

        @Override public long sequence() { return sequence; }

        @Override public String eventTypeName() { return eventTypeName; }
    }
}
