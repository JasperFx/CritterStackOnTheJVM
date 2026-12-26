package net.jasperfx.events.grouping;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.LetterEvents.SimpleAggregate;
import org.junit.jupiter.api.Test;

/**
 * JVM only: fanning the children of an event out into events of their own.
 *
 * <p>The last three tests hold a difference from JasperFx 3.38.1 that was measured on .NET. A fanned-out child
 * is a copy of its parent with the parent's id, and JasperFx's {@code Event<T>} is equal to another of the same
 * data type and id. {@code EventSlice.ApplyFanOutRules} starts with {@code Distinct()}, so the children of one
 * parent that are already in the slice when the rules are applied (after a fan-out before grouping, or on a
 * second call) collapse into the first of them: three movements of one journey become one. Here an event is in a
 * slice once by being the same object, so every child stays.
 */
class FanOutTests {
    record Movement(String direction, double distance) {}
    record Stop(String state) {}
    record Travel(List<Movement> movements, List<Stop> stops) {}
    record Other(String name) {}

    private static final Travel TRAVEL = new Travel(
            List.of(new Movement("N", 1), new Movement("E", 2), new Movement("S", 3)), List.of(new Stop("TX"), new Stop("OK")));

    private static List<String> names(List<? extends EventEnvelope<?>> events) {
        return events.stream().map(e -> e.data().getClass().getSimpleName()).toList();
    }

    @Test
    void children_follow_their_parent_and_carry_its_metadata() {
        var before = Event.of(new Other("before")).sequence(4);
        var parent = Event.of(TRAVEL).sequence(5).tenantId("red").correlationId("flow").version(2);
        var after = Event.of(new Other("after")).sequence(6);
        var events = new ArrayList<EventEnvelope<?>>(List.of(before, parent, after));

        EventLists.fanOut(events, Travel.class, Travel::movements);

        assertEquals(List.of("Other", "Travel", "Movement", "Movement", "Movement", "Other"), names(events));
        var child = events.get(2);
        assertEquals(new Movement("N", 1), child.data());
        assertEquals(parent.id(), child.id());
        assertEquals(5, child.sequence());
        assertEquals("red", child.tenantId());
        assertEquals("flow", child.correlationId());
        assertEquals(2, child.version());
    }

    @Test
    void a_fan_out_by_event_sees_the_parents_metadata() {
        var parent = Event.of(TRAVEL).tenantId("red");
        var events = new ArrayList<EventEnvelope<?>>(List.of(parent));

        EventLists.fanOutEvents(events, Travel.class, e -> List.of(new Other(e.tenantId())));

        assertEquals(new Other("red"), events.get(1).data());
    }

    @Test
    void an_operator_names_its_source_type_and_mode() {
        var after = FanOutOperator.ofData(Travel.class, Travel::movements);
        assertEquals(Travel.class, after.originatingType());
        assertEquals(FanoutMode.AFTER_GROUPING, after.mode());

        var before = FanOutOperator.ofEvent(Travel.class, e -> e.data().stops()).mode(FanoutMode.BEFORE_GROUPING);
        assertEquals(FanoutMode.BEFORE_GROUPING, before.mode());
        assertEquals(List.of("Travel", "Stop", "Stop"), names(before.apply(new ArrayList<>(List.of(Event.of(TRAVEL))))));
    }

    @Test
    void two_fan_outs_of_one_parent_applied_together_keep_every_child() {
        var slice = new EventSlice<SimpleAggregate, Integer>(1, "t", List.of(Event.of(TRAVEL).sequence(5)));

        slice.applyFanOutRules(List.of(
                FanOutOperator.ofData(Travel.class, Travel::movements), FanOutOperator.ofData(Travel.class, Travel::stops)));

        // as on .NET, where one call applies both rules: the later rule's children sit right behind the parent
        assertEquals(List.of("Travel", "Stop", "Stop", "Movement", "Movement", "Movement"), names(slice.events()));
    }

    @Test
    void a_second_fan_out_keeps_the_children_of_the_first() {
        var slice = new EventSlice<SimpleAggregate, Integer>(1, "t", List.of(Event.of(TRAVEL).sequence(5)));

        slice.fanOut(Travel.class, Travel::movements);
        assertEquals(List.of("Travel", "Movement", "Movement", "Movement"), names(slice.events()));

        // JasperFx 3.38.1, measured: Travel, Stop, Stop, Movement
        slice.fanOut(Travel.class, Travel::stops);
        assertEquals(List.of("Travel", "Stop", "Stop", "Movement", "Movement", "Movement"), names(slice.events()));
    }

    @Test
    void the_same_on_every_slice_of_a_group() {
        var group = new SliceGroup<SimpleAggregate, Integer>("t");
        group.addEvent(1, Event.of(TRAVEL).sequence(5));

        group.fanOutOnEach(Travel.class, Travel::movements);
        group.fanOutOnEach(Travel.class, Travel::stops);

        // JasperFx 3.38.1, measured: Travel, Stop, Stop, Movement
        assertEquals(List.of("Travel", "Stop", "Stop", "Movement", "Movement", "Movement"), names(group.findSlice(1).events()));
    }

    @Test
    void children_fanned_out_before_grouping_all_reach_their_slice() {
        var slicer = new RuleBasedEventSlicer<SimpleAggregate, Integer>(Integer.class)
                .fanOut(Travel.class, Travel::movements, FanoutMode.BEFORE_GROUPING)
                .identity(Movement.class, m -> 7);
        assertTrue(slicer.hasBeforeGroupingFanOut());

        var group = new SliceGroup<SimpleAggregate, Integer>("t");
        slicer.slice(null, new ArrayList<>(List.of(Event.of(TRAVEL).sequence(5))), group);

        // JasperFx 3.38.1, measured: the slice holds the first movement only
        assertEquals(TRAVEL.movements(), group.findSlice(7).events().stream().map(EventEnvelope::data).toList());
    }

    @Test
    void an_event_two_rules_put_in_a_slice_is_in_it_once() {
        var parent = Event.of(TRAVEL).sequence(5);
        var slice = new EventSlice<SimpleAggregate, Integer>(1, "t", List.of(parent, parent));

        slice.applyFanOutRules(List.of());

        assertEquals(List.of("Travel"), names(slice.events()));
    }
}
