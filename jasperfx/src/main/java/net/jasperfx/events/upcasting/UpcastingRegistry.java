package net.jasperfx.events.upcasting;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import net.jasperfx.internal.KeyLookup;

/**
 * The upcasts a store knows, by the stored event type name each takes. JasperFx's {@code UpcastingRegistry}:
 * a store asks it for a transformation when it reads an event, and reads the body through the transformation
 * when there is one.
 *
 * <p>A later registration for a name replaces the earlier one. The lookup by name is read without a lock;
 * registering is for the time a store is configured.
 */
public class UpcastingRegistry {
    private final KeyLookup<String, UpcastTransformation> byName = new KeyLookup<>();
    private final List<UpcastTransformation> all = new ArrayList<>();

    /** True when at least one upcast is registered. */
    public boolean hasAny() { return !all.isEmpty(); }

    /** Every transformation registered, in the order of registration, the replaced ones included. */
    public List<UpcastTransformation> allTransformations() { return Collections.unmodifiableList(all); }

    /** The transformation that takes events stored under the name, or null. */
    public UpcastTransformation findTransformation(String eventTypeName) {
        return byName.get(eventTypeName);
    }

    /** Whether events stored under the name are upcast. */
    public boolean isUpcastSource(String eventTypeName) {
        return byName.get(eventTypeName) != null;
    }

    /** Registers a transformation; it replaces an earlier one for the same stored name. */
    public synchronized UpcastingRegistry register(UpcastTransformation transformation) {
        Objects.requireNonNull(transformation, "transformation");
        all.add(transformation);
        byName.put(transformation.eventTypeName(), transformation);
        return this;
    }

    /** Upcasts the events stored under the old class's conventional name to the new class. */
    public <OLD, NEW> UpcastingRegistry upcast(Class<OLD> oldEventType, Class<NEW> eventType, Function<? super OLD, ? extends NEW> upcast) {
        return register(UpcastTransformation.of(oldEventType, eventType, upcast));
    }

    /** Upcasts the events stored under the name, read as the old class, to the new class. */
    public <OLD, NEW> UpcastingRegistry upcast(
        String eventTypeName, Class<OLD> oldEventType, Class<NEW> eventType, Function<? super OLD, ? extends NEW> upcast) {
        return register(UpcastTransformation.of(oldEventType, eventType, upcast, eventTypeName));
    }

    /** Upcasts the events stored under the class's conventional name from their stored JSON. */
    public <NEW> UpcastingRegistry upcastJson(Class<NEW> eventType, Function<String, ? extends NEW> upcast) {
        return register(UpcastTransformation.fromJson(eventType, upcast));
    }

    /** Upcasts the events stored under the name from their stored JSON. */
    public <NEW> UpcastingRegistry upcastJson(String eventTypeName, Class<NEW> eventType, Function<String, ? extends NEW> upcast) {
        return register(UpcastTransformation.fromJson(eventType, upcast, eventTypeName));
    }

    /** Registers upcaster classes. */
    public UpcastingRegistry upcast(EventUpcaster... upcasters) {
        for (var upcaster : upcasters) {
            register(UpcastTransformation.of(upcaster));
        }
        return this;
    }
}
