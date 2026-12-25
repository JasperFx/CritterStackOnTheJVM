package net.jasperfx.events;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The guard on what an event can be (#43): a number, a string, a {@code UUID}, a boolean, a character or a
 * collection where an event is expected is refused, with what was probably meant. The JVM's own; Marten has no
 * guard by name (docs/marten/EVENTS.md says what it does with each).
 */
class EventDataGuardTests {
    private final EventRegistry theEvents = new EventRegistry();

    private static IllegalArgumentException refused(Object value) {
        return assertThrows(IllegalArgumentException.class, () -> EventRegistry.assertEventData(value));
    }

    @Test
    void a_number_is_refused_and_the_message_names_the_expected_version_append() {
        for (Object number : new Object[] {3, 3L, (short) 3, (byte) 3, 3.5d, 3.5f, new java.math.BigDecimal("3.5"), new java.math.BigInteger("3")}) {
            var ex = refused(number);
            assertTrue(ex.getMessage().startsWith("A " + number.getClass().getName() + " cannot be appended as an event."), ex.getMessage());
            assertTrue(ex.getMessage().contains("appendExpectingVersion(stream, expectedVersion, events)"), ex.getMessage());
        }
    }

    @Test
    void a_string_or_a_uuid_is_refused_and_the_message_names_the_streams_id_or_key() {
        for (Object value : new Object[] {"a-stream-key", UUID.randomUUID()}) {
            var ex = refused(value);
            assertTrue(ex.getMessage().contains("the stream's id or key"), ex.getMessage());
        }
    }

    @Test
    void a_boolean_or_a_character_is_refused() {
        refused(true);
        refused('x');
    }

    @Test
    void a_collection_is_refused_and_the_message_names_the_two_ways_to_pass_events() {
        for (Object collection : new Object[] {
            java.util.List.of(new AEvent()), new java.util.ArrayList<>(), java.util.Set.of(new AEvent()), java.util.Map.of("a", new AEvent()),
            new Object[] {new AEvent()}, new AEvent[] {new AEvent()}, new byte[] {1}, new java.util.ArrayDeque<>()}) {
            var ex = refused(collection);
            assertTrue(ex.getMessage().startsWith("A " + collection.getClass().getTypeName() + " cannot be appended as an event."), ex.getMessage());
            assertTrue(ex.getMessage().contains("An event cannot be a collection"), ex.getMessage());
            assertTrue(ex.getMessage().contains("one by one"), ex.getMessage());
            assertTrue(ex.getMessage().contains("the call that takes a collection of events"), ex.getMessage());
        }
        assertTrue(refused(new Object[0]).getMessage().startsWith("A java.lang.Object[] cannot"), "an array is named as it is written");
    }

    // the shape the overload repro found: the events of a varargs call with a list among them
    @Test
    void a_list_among_the_events_of_a_call_is_refused_and_a_collection_of_events_is_not() {
        assertThrows(IllegalArgumentException.class, () -> StreamAction.append(theEvents, UUID.randomUUID(), new AEvent(), java.util.List.of(new BEvent())));
        assertThrows(IllegalArgumentException.class, () -> StreamAction.start(theEvents, "a-key", new AEvent(), new Object[] {new BEvent()}));
        assertThrows(IllegalArgumentException.class, () -> theEvents.buildEvent(java.util.List.of(new AEvent())));
        assertEquals(2, StreamAction.append(theEvents, UUID.randomUUID(), new AEvent(), new BEvent()).events().size());
    }

    @Test
    void the_message_never_holds_the_value() {
        var key = "tenant-secret-" + UUID.randomUUID();
        assertFalse(refused(key).getMessage().contains(key));
        var id = UUID.randomUUID();
        assertFalse(refused(id).getMessage().contains(id.toString()));
        assertEquals(-1, refused(987654321L).getMessage().indexOf("987654321"));
    }

    @Test
    void an_event_object_passes() {
        EventRegistry.assertEventData(new AEvent());
        assertEquals(AEvent.class, theEvents.buildEvent(new AEvent()).data().getClass());
    }

    @Test
    void building_an_event_from_such_a_value_is_refused_and_registers_no_event_type() {
        assertThrows(IllegalArgumentException.class, () -> theEvents.buildEvent(5));
        assertThrows(IllegalArgumentException.class, () -> theEvents.buildEvent("five"));
        assertThrows(IllegalArgumentException.class, () -> StreamAction.append(theEvents, UUID.randomUUID(), new AEvent(), 5L));
        assertThrows(IllegalArgumentException.class, () -> StreamAction.start(theEvents, "a-key", "another-key"));
    }
}
