package net.jasperfx.events.upcasting;

import java.util.Objects;
import net.jasperfx.events.EventTypeNames;

/**
 * An upcaster from one event class to another. JasperFx's {@code EventUpcaster<TOldEvent, TEvent>}: the stored
 * body is read as the old class, and {@link #upcast(Object)} makes the new event of it. It takes the events
 * stored under the old class's conventional name unless {@link #eventTypeName()} is overridden.
 *
 * <p>Java erases the type arguments, so the constructor names the two classes.
 */
public abstract class TypedEventUpcaster<OLD, NEW> implements EventUpcaster {
    private final Class<OLD> oldEventType;
    private final Class<NEW> eventType;

    protected TypedEventUpcaster(Class<OLD> oldEventType, Class<NEW> eventType) {
        this.oldEventType = Objects.requireNonNull(oldEventType, "oldEventType");
        this.eventType = Objects.requireNonNull(eventType, "eventType");
    }

    @Override public Class<?> eventType() { return eventType; }

    @Override public String eventTypeName() { return EventTypeNames.forType(oldEventType); }

    @Override
    public final Object upcast(UpcastPayload payload) {
        return upcast(payload.as(oldEventType));
    }

    /** The new event made of the old one. */
    protected abstract NEW upcast(OLD oldEvent);
}
