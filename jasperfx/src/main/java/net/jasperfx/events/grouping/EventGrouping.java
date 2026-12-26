package net.jasperfx.events.grouping;

import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;

/**
 * Where a grouper puts events: each event under the identity of every projected document it applies to.
 * JasperFx's {@code IEventGrouping<TId>}.
 *
 * <p>.NET picks among three readings of {@code AddEvents<TEvent>} by what {@code TEvent} is. Here each has its
 * own method: by the event's data ({@link #addEvents(Class, Function, Iterable)}), by the event with its data
 * typed ({@link #addEventsByEnvelope(Class, Function, Iterable)}) and by any event
 * ({@link #addEventsByEnvelope(Function, Iterable)}).
 */
public interface EventGrouping<ID> {
    /** Puts an event under an identity. An identity that is null or empty is ignored. */
    void addEvent(ID id, EventEnvelope<?> event);

    void addEvents(ID id, Iterable<? extends EventEnvelope<?>> events);

    /** Puts every event whose data is of the type under the identity its data gives. */
    <E> void addEvents(Class<E> eventType, Function<? super E, ? extends ID> singleIdSource, Iterable<? extends EventEnvelope<?>> events);

    /** Puts every event whose data is of the type under each identity its data gives. */
    <E> void addEventsToMany(
        Class<E> eventType, Function<? super E, ? extends Iterable<? extends ID>> multipleIdSource,
        Iterable<? extends EventEnvelope<?>> events);

    /** Puts every event whose data is of the type under the identity the event gives. */
    <E> void addEventsByEnvelope(
        Class<E> eventType, Function<? super EventEnvelope<E>, ? extends ID> singleIdSource,
        Iterable<? extends EventEnvelope<?>> events);

    /** Puts every event under the identity the event gives. */
    void addEventsByEnvelope(Function<? super EventEnvelope<?>, ? extends ID> singleIdSource, Iterable<? extends EventEnvelope<?>> events);

    /** Puts every event whose data is of the type under each identity the event gives. */
    <E> void addEventsToManyByEnvelope(
        Class<E> eventType, Function<? super EventEnvelope<E>, ? extends Iterable<? extends ID>> multipleIdSource,
        Iterable<? extends EventEnvelope<?>> events);

    /** Fans out, in every slice, the events whose data is of the source type. */
    <SRC, CHILD> void fanOutOnEach(Class<SRC> sourceType, Function<? super SRC, ? extends Iterable<? extends CHILD>> fanOut);
}
