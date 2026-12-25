package net.jasperfx.events;

import net.jasperfx.events.daemon.EventFailureContext;
import net.jasperfx.events.daemon.ShardFailureCategory;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Ported from Marten 10.7.0's {@code CoreTests/Exceptions/EventFailureContextTests.cs}: the two exceptions of the
 * read path declare their own category and name the event. The three tests of that class about the daemon's
 * {@code ShardFailure} and the dead-letter event belong to the daemon's node.
 */
class EventFailureContextTests {
    @Test
    void deserialization_failure_declares_its_category_and_names_the_event() {
        var cause = new ArithmeticException("Boom!");
        EventFailureContext exception = new EventDeserializationFailureException(4815, "corrupted_event", cause);

        assertEquals(ShardFailureCategory.EVENT_SERIALIZATION, exception.category());
        assertEquals(4815, exception.sequence());
        assertEquals("corrupted_event", exception.eventTypeName());
        // raised while the row is read, before there is an event, so nothing else is known
        assertNull(exception.eventId());
        assertNull(exception.streamId());
        assertNull(exception.streamKey());
        assertNull(exception.tenantId());
        assertNull(exception.version());
        assertSame(cause, ((Throwable) exception).getCause());
    }

    // marten#6003: a store that read the stream and tenant columns first hands them over
    @Test
    void deserialization_failure_carries_the_stream_and_tenant_the_store_read_first() {
        var stream = UUID.randomUUID();
        EventFailureContext byId = new EventDeserializationFailureException(7, "corrupted_event", new ArithmeticException()).stream(stream, null, "green");
        assertEquals(stream, byId.streamId());
        assertNull(byId.streamKey());
        assertEquals("green", byId.tenantId());

        EventFailureContext byKey = new EventDeserializationFailureException(8, "corrupted_event", new ArithmeticException()).stream(null, "", "green");
        assertNull(byKey.streamId());
        assertNull(byKey.streamKey(), "an empty key is no key");
    }

    @Test
    void unknown_event_type_is_a_separate_category_from_serialization() {
        EventFailureContext exception = new UnknownEventTypeException("trip_started", 1623);

        assertEquals(ShardFailureCategory.UNKNOWN_EVENT_TYPE, exception.category());
        assertEquals(1623, exception.sequence());
        assertEquals("trip_started", exception.eventTypeName());
    }

    @Test
    void unknown_event_type_reports_an_unknown_sequence_when_the_throw_site_has_no_row() {
        EventFailureContext exception = new UnknownEventTypeException("trip_started");

        assertEquals(UnknownEventTypeException.UNKNOWN_SEQUENCE, exception.sequence());
    }
}
