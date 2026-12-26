package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import java.util.UUID;
import net.jasperfx.events.LetterEvents.GuidId;
import net.jasperfx.events.LetterEvents.SimpleAggregate;
import net.jasperfx.events.LetterEvents.StringId;
import net.jasperfx.events.LetterEvents.User;
import net.jasperfx.events.daemon.ActionType;
import org.junit.jupiter.api.Test;

/** EventTests/EventSliceTests.cs (JasperFx v3.38.1). */
class EventSliceTests {
    private static <ID> Event<?> lastRaised(EventSlice<SimpleAggregate, ID> slice) {
        AggregateEventSlice<SimpleAggregate> view = slice;
        var raised = view.raisedEvents();
        return raised.get(raised.size() - 1);
    }

    private static EventSlice<SimpleAggregate, StringId> stringIdSlice() {
        return new EventSlice<>(new StringId(UUID.randomUUID().toString()), "foo");
    }

    @Test
    void add_event_on_guid_no_identifer() {
        var slice = new EventSlice<SimpleAggregate, UUID>(UUID.randomUUID(), "foo");
        slice.appendEvent(new AEvent());

        assertEquals(slice.id(), lastRaised(slice).streamId());
    }

    @Test
    void add_event_on_string_no_identifer() {
        var slice = new EventSlice<SimpleAggregate, String>(UUID.randomUUID().toString(), "foo");
        slice.appendEvent(new AEvent());

        assertEquals(slice.id(), lastRaised(slice).streamKey());
    }

    @Test
    void a_slice_can_be_keyed_by_a_raw_date_only() {
        var day = LocalDate.of(2026, 12, 19);
        var slice = new EventSlice<SimpleAggregate, LocalDate>(day, "foo");
        assertEquals(day, slice.id());

        slice.appendEvent(new AEvent());

        // a day is neither a Guid nor a string, so the raised event names no stream
        assertNull(lastRaised(slice).streamKey());
    }

    @Test
    void raise_event_on_supplied_guid_identifier() {
        var slice = new EventSlice<SimpleAggregate, String>(UUID.randomUUID().toString(), "foo");
        var streamId = UUID.randomUUID();
        slice.appendEvent(streamId, new AEvent());

        assertEquals(streamId, lastRaised(slice).streamId());
    }

    @Test
    void raise_event_on_supplied_string_identifier() {
        var slice = new EventSlice<SimpleAggregate, String>(UUID.randomUUID().toString(), "foo");
        var streamKey = UUID.randomUUID().toString();
        slice.appendEvent(streamKey, new AEvent());

        assertEquals(streamKey, lastRaised(slice).streamKey());
    }

    @Test
    void raise_event_on_supplied_guid_backed_strong_identifier() {
        var id = new GuidId(UUID.randomUUID());
        var slice = new EventSlice<SimpleAggregate, GuidId>(id, "foo");
        slice.appendEvent(new AEvent());

        assertEquals(id.value(), lastRaised(slice).streamId());
    }

    @Test
    void raise_event_on_supplied_string_backed_strong_identifier() {
        var id = new StringId(UUID.randomUUID().toString());
        var slice = new EventSlice<SimpleAggregate, StringId>(id, "foo");
        slice.appendEvent(new AEvent());

        assertEquals(id.value(), lastRaised(slice).streamKey());
    }

    @Test
    void reference_a_document_and_retrieve_it_back_out() {
        var slice = stringIdSlice();
        var user = new User("admin", "Comic Book Guy");
        slice.reference(user);

        assertEquals(user, References.tryFind(slice.events(), User.class));

        var last = slice.events().get(slice.events().size() - 1);
        var reference = assertInstanceOf(References.class, last.data());
        assertEquals(user, reference.entity());
    }

    @Test
    void update_a_document_and_retrieve_it_back_out() {
        var slice = stringIdSlice();
        var user = new User("admin", "Comic Book Guy");
        slice.addEvent(Event.of(new Updated<>(StorageConstants.DEFAULT_TENANT_ID, user, ActionType.STORE)));

        assertEquals(user, References.tryFind(slice.events(), User.class));
    }

    @Test
    void miss_on_try_find_reference() {
        assertNull(References.tryFind(stringIdSlice().events(), User.class));
    }

    @Test
    void all_references_with_none() {
        assertTrue(References.allReferenced(stringIdSlice().events(), User.class).isEmpty());
    }

    @Test
    void all_references_with_hits() {
        var slice = stringIdSlice();
        var user1 = new User("admin", "Comic Book Guy");
        var user2 = new User("power", "Power Guy");
        slice.reference(user1);
        slice.reference(user2);

        var referenced = References.allReferenced(slice.events(), User.class);
        assertEquals(user1, referenced.get(0));
        assertEquals(user2, referenced.get(1));
    }

    @Test
    void default_action_is_nothing() {
        assertEquals(ActionType.NOTHING, stringIdSlice().resultingAction());
    }

    @Test
    void override_action() {
        var slice = stringIdSlice();
        slice.recordAction(ActionType.DELETE);

        assertEquals(ActionType.DELETE, slice.resultingAction());
    }

    // ---- JVM only

    /** JVM only: a reference to another class of entity is not found as this one. */
    @Test
    void a_reference_is_found_by_the_class_of_its_entity() {
        var slice = stringIdSlice();
        slice.reference("a string, not a user");

        assertNull(References.tryFind(slice.events(), User.class));
        assertEquals("a string, not a user", References.tryFind(slice.events(), String.class));
    }

    /** JVM only: the stream action of a slice is a start only when its first event is the stream's first. */
    @Test
    void the_action_type_follows_the_first_event_unless_it_is_set() {
        var slice = new EventSlice<SimpleAggregate, UUID>(UUID.randomUUID(), "foo");
        slice.addEvent(Event.of(new AEvent()).version(1));
        assertEquals(StreamActionType.START, slice.actionType());

        var later = new EventSlice<SimpleAggregate, UUID>(UUID.randomUUID(), "foo");
        later.addEvent(Event.of(new AEvent()).version(4));
        assertEquals(StreamActionType.APPEND, later.actionType());

        later.actionType(StreamActionType.START);
        assertEquals(StreamActionType.START, later.actionType());
    }
}
