package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import net.jasperfx.events.LetterEvents.SimpleAggregate;
import org.junit.jupiter.api.Test;

/** EventTests/when_replacing_event_in_slice_for_enrichment.cs (JasperFx v3.38.1). */
class when_replacing_event_in_slice_for_enrichment {
    record SimpleEvent(long number, UUID userId) {}
    record ComplexEvent(long number, EnrichedUser user) {}
    record EnrichedUser(UUID id, String userName) {}

    private final EventSlice<SimpleAggregate, UUID> theSlice;
    private final Event<SimpleEvent> theOriginalEvent;

    when_replacing_event_in_slice_for_enrichment() {
        var e1 = new SimpleEvent(1, UUID.randomUUID());
        var e2 = new SimpleEvent(2, UUID.randomUUID());
        var e3 = new SimpleEvent(3, UUID.randomUUID());
        var e4 = new SimpleEvent(4, UUID.randomUUID());

        theSlice = new EventSlice<>(UUID.randomUUID(), StorageConstants.DEFAULT_TENANT_ID);

        theOriginalEvent = Event.of(e3)
                .sequence(111)
                .version(22)
                .timestamp(Instant.parse("2026-12-21T00:00:00Z"))
                .causationId(UUID.randomUUID().toString())
                .correlationId(UUID.randomUUID().toString())
                .aggregateTypeName("Something")
                .userName(UUID.randomUUID().toString());
        theOriginalEvent.withHeader("color", "blue");

        theSlice.addEvent(Event.of(e1));
        theSlice.addEvent(Event.of(e2));
        theSlice.addEvent(theOriginalEvent);
        theSlice.addEvent(Event.of(e4));
    }

    @Test
    void replace_event_with_new_data() {
        var newEvent = theSlice.replaceEvent(theOriginalEvent,
                new ComplexEvent(theOriginalEvent.data().number(), new EnrichedUser(theOriginalEvent.data().userId(), "Hank")));

        assertSame(newEvent, theSlice.events().get(2));

        assertEquals(111, newEvent.sequence());
        assertEquals("blue", newEvent.headers().get("color"));
        assertEquals(theOriginalEvent.correlationId(), newEvent.correlationId());
        assertEquals(theOriginalEvent.causationId(), newEvent.causationId());
    }

    @Test
    void replace_by_index() {
        theSlice.replaceEvent(0, new ComplexEvent(1, new EnrichedUser(UUID.randomUUID(), "Bill")));

        var data = assertInstanceOf(ComplexEvent.class, theSlice.events().get(0).data());
        assertEquals("Bill", data.user().userName());
    }

    @Test
    void replace_by_index_keeps_the_correlation_and_causation() {
        var newEvent = theSlice.replaceEvent(2, new ComplexEvent(3, new EnrichedUser(UUID.randomUUID(), "Hank")));

        assertEquals(theOriginalEvent.correlationId(), newEvent.correlationId());
        assertEquals(theOriginalEvent.causationId(), newEvent.causationId());
    }

    /** JVM only: an event that is not in the slice cannot be replaced. */
    @Test
    void replacing_an_event_the_slice_does_not_hold_is_refused() {
        var stranger = Event.of(new SimpleEvent(9, UUID.randomUUID()));

        var refused = assertThrows(IllegalArgumentException.class, () -> theSlice.replaceEvent(stranger, "anything"));
        assertEquals("Cannot find this event within the slice", refused.getMessage());
    }
}
