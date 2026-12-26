package net.jasperfx.events.upcasting;

import java.util.Objects;
import net.jasperfx.events.EventTypeNames;

/**
 * An upcaster that reads the stored JSON itself. JasperFx's {@code SystemTextJson.EventUpcaster<TEvent>}, which
 * is handed a parsed document; this module has no JSON library, so the JVM form is handed the text. A store
 * offers the same over its serializer's tree type.
 *
 * <p>It takes the events stored under the new class's conventional name unless {@link #eventTypeName()} is
 * overridden: this form is for an event whose shape changed and whose name did not.
 */
public abstract class JsonEventUpcaster<NEW> implements EventUpcaster {
    private final Class<NEW> eventType;

    protected JsonEventUpcaster(Class<NEW> eventType) {
        this.eventType = Objects.requireNonNull(eventType, "eventType");
    }

    @Override public Class<?> eventType() { return eventType; }

    @Override public String eventTypeName() { return EventTypeNames.forType(eventType); }

    @Override
    public final Object upcast(UpcastPayload payload) {
        return upcast(payload.json());
    }

    /** The new event made of the stored JSON. */
    protected abstract NEW upcast(String json);
}
