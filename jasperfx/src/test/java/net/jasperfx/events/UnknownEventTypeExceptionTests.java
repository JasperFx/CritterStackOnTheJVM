package net.jasperfx.events;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ported from Marten 10.7.0's {@code CoreTests/Exceptions/UnknownEventTypeExceptionTests.cs}. The remedy the message
 * names is the JVM's ({@code events.addEventType(type)}, not {@code StoreOptions.Events.AddEventType(type)}).
 */
class UnknownEventTypeExceptionTests {
    @Test
    void the_alias_is_quoted_before_the_sentence_ends() {
        var ex = new UnknownEventTypeException("trip_started");

        assertTrue(ex.getMessage().startsWith("Unknown event type name 'trip_started'. "), ex.getMessage());
        assertFalse(ex.getMessage().contains("'trip_started.'"), ex.getMessage());
    }

    @Test
    void names_the_registration_remedy() {
        var ex = new UnknownEventTypeException("trip_started");

        assertTrue(ex.getMessage().contains("events.addEventType(type)"), ex.getMessage());
    }

    @Test
    void carries_the_alias_and_the_default_sequence() {
        var ex = new UnknownEventTypeException("trip_started");

        assertEquals("trip_started", ex.eventTypeName());
        assertEquals(UnknownEventTypeException.UNKNOWN_SEQUENCE, ex.sequence());
    }

    // Marten: Bug_1019_event_type_not_found_bad_exception_message, the stored type name is in the message
    @Test
    void the_message_names_the_class_the_row_was_stored_for_when_there_is_one() {
        var ex = new UnknownEventTypeException("trip_started", 12, "Elsewhere.TripStarted, Elsewhere");
        assertTrue(ex.getMessage().startsWith("Unknown event type name 'trip_started', stored for the class 'Elsewhere.TripStarted, Elsewhere'"), ex.getMessage());
        assertEquals("trip_started", ex.eventTypeName());
        assertEquals(12, ex.sequence());

        assertEquals(new UnknownEventTypeException("trip_started", 12).getMessage(), new UnknownEventTypeException("trip_started", 12, null).getMessage());
        assertEquals(new UnknownEventTypeException("trip_started", 12).getMessage(), new UnknownEventTypeException("trip_started", 12, "").getMessage());
    }
}
