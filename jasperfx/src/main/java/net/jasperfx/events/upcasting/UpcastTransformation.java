package net.jasperfx.events.upcasting;

import java.util.Objects;
import java.util.function.Function;
import net.jasperfx.events.EventTypeNames;

/**
 * One registered upcast: the stored event type name it takes, the class of the event it returns, and the
 * function between them. JasperFx's {@code UpcastTransformation}.
 *
 * <p>JasperFx keeps a synchronous and an asynchronous function, and has forms registered as asynchronous only.
 * The JVM port's reads block, so a transformation has one function and there is no asynchronous-only form.
 */
public final class UpcastTransformation {
    private final Class<?> eventType;
    private final String eventTypeName;
    private final Function<UpcastPayload, Object> upcast;

    public UpcastTransformation(Class<?> eventType, String eventTypeName, Function<UpcastPayload, Object> upcast) {
        this.eventType = Objects.requireNonNull(eventType, "eventType");
        this.eventTypeName = Objects.requireNonNull(eventTypeName, "eventTypeName");
        this.upcast = Objects.requireNonNull(upcast, "upcast");
    }

    /** The class of the event the transformation returns. */
    public Class<?> eventType() { return eventType; }

    /** The stored event type name the transformation takes. */
    public String eventTypeName() { return eventTypeName; }

    /** The function from the stored body to the event. */
    public Function<UpcastPayload, Object> upcast() { return upcast; }

    /** The event made of the stored body. */
    public Object upcast(UpcastPayload payload) {
        return upcast.apply(payload);
    }

    /** From one event class to another, for the events stored under the old class's conventional name. */
    public static <OLD, NEW> UpcastTransformation of(Class<OLD> oldEventType, Class<NEW> eventType, Function<? super OLD, ? extends NEW> upcast) {
        return of(oldEventType, eventType, upcast, null);
    }

    /** From one event class to another, for the events stored under the name; null is the old class's conventional name. */
    public static <OLD, NEW> UpcastTransformation of(
        Class<OLD> oldEventType, Class<NEW> eventType, Function<? super OLD, ? extends NEW> upcast, String eventTypeName) {
        Objects.requireNonNull(oldEventType, "oldEventType");
        Objects.requireNonNull(upcast, "upcast");
        return new UpcastTransformation(
            eventType,
            eventTypeName != null ? eventTypeName : EventTypeNames.forType(oldEventType),
            payload -> upcast.apply(payload.as(oldEventType)));
    }

    /** From the stored JSON to an event class, for the events stored under that class's conventional name. */
    public static <NEW> UpcastTransformation fromJson(Class<NEW> eventType, Function<String, ? extends NEW> upcast) {
        return fromJson(eventType, upcast, null);
    }

    /** From the stored JSON to an event class, for the events stored under the name; null is the class's conventional name. */
    public static <NEW> UpcastTransformation fromJson(Class<NEW> eventType, Function<String, ? extends NEW> upcast, String eventTypeName) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(upcast, "upcast");
        return new UpcastTransformation(
            eventType,
            eventTypeName != null ? eventTypeName : EventTypeNames.forType(eventType),
            payload -> upcast.apply(payload.json()));
    }

    /** The transformation an upcaster class stands for. */
    public static UpcastTransformation of(EventUpcaster upcaster) {
        Objects.requireNonNull(upcaster, "upcaster");
        return new UpcastTransformation(upcaster.eventType(), upcaster.eventTypeName(), upcaster::upcast);
    }
}
