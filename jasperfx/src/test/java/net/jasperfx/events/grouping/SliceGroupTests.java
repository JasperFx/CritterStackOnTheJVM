package net.jasperfx.events.grouping;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.LetterEvents.SimpleAggregate;
import org.junit.jupiter.api.Test;

/** EventTests/Grouping/SliceGroupTests.cs (JasperFx v3.38.1). */
class SliceGroupTests {
    interface ColorEvent { String color(); }
    interface TaggedEvent { List<String> tags(); }
    record Added(int number, String color) implements ColorEvent {}
    record Subtracted(int number, String color) implements ColorEvent {}
    record Started(List<String> tags) implements TaggedEvent {}
    record Ended(List<String> tags) implements TaggedEvent {}

    static final class TestEventSet {
        int sequence;
        final List<Event<?>> all = new ArrayList<>();

        Event<?> added(int number, String color) { return add(new Added(number, color)); }
        Event<?> subtracted(int number, String color) { return add(new Subtracted(number, color)); }
        Event<?> started(String... tags) { return add(new Started(List.of(tags))); }
        Event<?> ended(String... tags) { return add(new Ended(List.of(tags))); }

        private Event<?> add(Object data) {
            var e = Event.of(data).sequence(++sequence);
            all.add(e);
            return e;
        }
    }

    private static List<EventEnvelope<?>> eventsOf(SliceGroup<SimpleAggregate, String> group, String id) {
        return group.findSlice(id).events();
    }

    @Test
    void just_add_events() {
        var events = new TestEventSet();
        events.added(1, "blue");
        events.added(2, "blue");
        events.added(3, "blue");

        var group = new SliceGroup<SimpleAggregate, UUID>();
        var streamId = UUID.randomUUID();
        group.addEvents(streamId, events.all);

        assertEquals(events.all, group.findSlice(streamId).events());
    }

    @Test
    void do_not_add_event_if_the_id_is_default() {
        var events = new TestEventSet();
        events.added(1, "blue");
        events.added(2, "blue");
        events.added(3, "blue");

        var group = new SliceGroup<SimpleAggregate, UUID>();
        var empty = new UUID(0, 0);
        group.addEvents(empty, events.all);
        assertTrue(group.slices().isEmpty());

        group.addEvent(empty, events.all.get(0));
        assertTrue(group.slices().isEmpty());
    }

    @Test
    void sort_by_event_type() {
        var events = new TestEventSet();
        var e1 = events.added(1, "blue");
        var e2 = events.added(2, "green");
        var e3 = events.added(3, "red");
        var e4 = events.added(4, "blue");
        var e5 = events.added(5, "red");
        var e6 = events.added(6, "green");

        var group = new SliceGroup<SimpleAggregate, String>();
        group.addEvents(ColorEvent.class, ColorEvent::color, events.all);

        assertEquals(List.of(e1, e4), eventsOf(group, "blue"));
        assertEquals(List.of(e2, e6), eventsOf(group, "green"));
        assertEquals(List.of(e3, e5), eventsOf(group, "red"));
    }

    @Test
    void sort_by_metadata_and_type() {
        var events = new TestEventSet();
        var e1 = events.added(1, "blue");
        var e2 = events.added(2, "green");
        var e3 = events.added(3, "red");
        var e4 = events.added(4, "blue");
        var e5 = events.added(5, "red");
        var e6 = events.added(6, "green");

        for (var e : events.all) e.streamKey("a");

        var group = new SliceGroup<SimpleAggregate, String>();
        group.addEventsByEnvelope(ColorEvent.class, e -> e.streamKey() + ":" + e.data().color(), events.all);

        assertEquals(List.of(e1, e4), eventsOf(group, "a:blue"));
        assertEquals(List.of(e2, e6), eventsOf(group, "a:green"));
        assertEquals(List.of(e3, e5), eventsOf(group, "a:red"));
    }

    @Test
    void slice_by_many_identities_by_data_type() {
        var events = new TestEventSet();
        var e1 = events.started("blue", "green");
        var e2 = events.started("blue", "purple");
        events.ended("orange", "purple");
        var e4 = events.ended("blue", "pink");
        var e5 = events.started("pink", "green");
        var e6 = events.started("orange", "blue", "pink");

        var group = new SliceGroup<SimpleAggregate, String>();
        group.addEventsToMany(TaggedEvent.class, TaggedEvent::tags, events.all);

        assertEquals(List.of(e1, e2, e4, e6), eventsOf(group, "blue"));
        assertEquals(List.of(e1, e5), eventsOf(group, "green"));
        assertEquals(List.of(e4, e5, e6), eventsOf(group, "pink"));
    }

    @Test
    void slice_by_many_identities_by_event_type() {
        var events = new TestEventSet();
        var e1 = events.started("blue", "green");
        var e2 = events.started("blue", "purple");
        events.ended("orange", "purple");
        var e4 = events.ended("blue", "pink");
        var e5 = events.started("pink", "green");
        var e6 = events.started("orange", "blue", "pink");

        var group = new SliceGroup<SimpleAggregate, String>();
        group.addEventsToManyByEnvelope(TaggedEvent.class, e -> e.data().tags(), events.all);

        assertEquals(List.of(e1, e2, e4, e6), eventsOf(group, "blue"));
        assertEquals(List.of(e1, e5), eventsOf(group, "green"));
        assertEquals(List.of(e4, e5, e6), eventsOf(group, "pink"));
    }

    // ---- JVM only

    /** JVM only: what .NET's {@code default(TId)} skips, for each kind of identity. */
    @Test
    void an_empty_identity_of_any_kind_is_skipped() {
        var event = Event.of(new Added(1, "blue"));

        var byString = new SliceGroup<SimpleAggregate, String>();
        byString.addEvent(null, event);
        assertTrue(byString.slices().isEmpty());
        byString.addEvent("", event);
        assertEquals(1, byString.slices().size(), "an empty string is a value, as in .NET");

        var byInt = new SliceGroup<SimpleAggregate, Integer>();
        byInt.addEvent(0, event);
        assertTrue(byInt.slices().isEmpty());
        byInt.addEvent(7, event);
        assertEquals(1, byInt.slices().size());

        var byLong = new SliceGroup<SimpleAggregate, Long>();
        byLong.addEvent(0L, event);
        assertTrue(byLong.slices().isEmpty());
    }

    /** JVM only: slices come back in the order their identities were first seen. */
    @Test
    void slices_keep_the_order_their_identities_were_first_seen_in() {
        var events = new TestEventSet();
        events.added(1, "red");
        events.added(2, "blue");
        events.added(3, "red");
        events.added(4, "green");

        var group = new SliceGroup<SimpleAggregate, String>("tenant-a");
        group.addEvents(ColorEvent.class, ColorEvent::color, events.all);

        assertEquals("tenant-a", group.tenantId());
        assertEquals(List.of("red", "blue", "green"), group.slices().stream().map(s -> s.id()).toList());
        assertTrue(group.slices().stream().allMatch(s -> s.tenantId().equals("tenant-a")));
    }
}
