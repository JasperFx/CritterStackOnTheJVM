package net.jasperfx.projections;

import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * #55: which events a hand-written {@code evolve} is handed. One with an event base type {@code E} is handed the
 * events that are an {@code E}; .NET's {@code Evolve(TDoc?, TId, IEvent)} has no such type and is handed every one.
 */
class TypedEvolveTests {
    sealed interface TripEvent permits Started, Leg {}
    record Started(String city) implements TripEvent {}
    record Leg(int miles) implements TripEvent {}

    /** An open interface as the base type. */
    interface CargoEvent {}
    record Loaded(int tons) implements CargoEvent {}

    /** In no hierarchy: foreign to every typed projection here. */
    record Noted(String text) {}

    static class Trips extends SingleStreamProjection<String, UUID, TripEvent> {
        @Override
        public String evolve(String snapshot, UUID id, EventEnvelope<? extends TripEvent> event) {
            return switch (event.data()) {
                case Started s -> s.city();
                case Leg l -> snapshot + "+" + l.miles();
            };
        }
    }

    static class Cargo extends SingleStreamProjection<Integer, UUID, CargoEvent> {
        @Override
        public Integer evolve(Integer snapshot, UUID id, EventEnvelope<? extends CargoEvent> event) {
            CargoEvent data = event.data();
            return (snapshot == null ? 0 : snapshot) + ((Loaded) data).tons();
        }
    }

    /** Records what it is handed, read without the compiler's cast. */
    abstract static class Recording<E> extends SingleStreamProjection<List<Object>, UUID, E> {
        @Override
        public List<Object> evolve(List<Object> snapshot, UUID id, EventEnvelope<? extends E> event) {
            List<Object> seen = snapshot == null ? new ArrayList<>() : snapshot;
            Object data = ((EventEnvelope<?>) event).data();
            seen.add(data);
            return seen;
        }
    }

    /** {@code E} is named one class further down, where it is a type variable to {@link SingleStreamProjection}. */
    static class BehindAGenericBase extends Recording<TripEvent> {}

    static class EveryEvent extends SingleStreamProjection<List<Object>, UUID, Object> {
        @Override
        public List<Object> evolve(List<Object> snapshot, UUID id, EventEnvelope<?> event) {
            List<Object> seen = snapshot == null ? new ArrayList<>() : snapshot;
            seen.add(event.data());
            return seen;
        }
    }

    private static <S> S fold(Evolver<S> evolver, S state, Object... events) {
        for (Object event : events) state = evolver.evolve(state, UUID.randomUUID(), Event.of(event));
        return state;
    }

    /** An envelope with no data. {@link Event} refuses that; another implementation may not. */
    private static EventEnvelope<?> withoutData() {
        Event<?> event = Event.of(new Noted("no data"));
        return (EventEnvelope<?>) Proxy.newProxyInstance(TypedEvolveTests.class.getClassLoader(), new Class<?>[] {EventEnvelope.class},
            (proxy, method, arguments) -> {
                if (method.getName().equals("data")) return null;
                try {
                    return method.invoke(event, arguments);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
    }

    @Test
    void an_event_outside_a_sealed_base_type_leaves_the_snapshot_as_it_was() {
        Evolver<String> trips = Evolvers.forProjection(new Trips());
        assertEquals("Austin+5+7", fold(trips, null, new Noted("first"), new Started("Austin"), new Noted("middle"), new Leg(5), new Leg(7), new Noted("last")));
        assertNull(fold(trips, null, new Noted("alone")));
        String snapshot = "Austin";
        assertSame(snapshot, fold(trips, snapshot, new Noted("onto a snapshot")));
    }

    @Test
    void an_event_outside_an_open_interface_leaves_the_snapshot_as_it_was() {
        Evolver<Integer> cargo = Evolvers.forProjection(new Cargo());
        assertEquals(7, fold(cargo, null, new Noted("first"), new Loaded(3), new Noted("middle"), new Loaded(4), new Noted("last")));
    }

    @Test
    void an_event_without_data_is_not_an_event_of_the_base_type() {
        assertEquals("Austin", Evolvers.<String>forProjection(new Trips()).evolve("Austin", UUID.randomUUID(), withoutData()));
    }

    @Test
    void with_object_as_the_base_type_every_event_is_handed_over() {
        Evolver<List<Object>> every = Evolvers.forProjection(new EveryEvent());
        List<Object> seen = fold(every, null, new Started("Austin"), new Noted("one"));
        assertEquals(List.of(new Started("Austin"), new Noted("one")), seen);
        every.evolve(seen, UUID.randomUUID(), withoutData());
        assertEquals(3, seen.size());
        assertNull(seen.get(2));
    }

    @Test
    void behind_a_generic_base_class_the_base_type_is_not_known_and_every_event_is_handed_over() {
        Evolver<List<Object>> behind = Evolvers.forProjection(new BehindAGenericBase());
        assertEquals(Set.of(), behind.handledEventTypes());
        assertEquals(List.of(new Noted("one"), new Leg(5)), fold(behind, null, new Noted("one"), new Leg(5)));
    }
}
