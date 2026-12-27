package net.jasperfx.internal;

import net.jasperfx.events.EventEnvelope;
import net.jasperfx.projections.SingleStreamProjection;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;

/**
 * The events' common base type {@code E} of a hand-written {@link SingleStreamProjection}, read once from its
 * declaration, and which events are one (#55). An {@code evolve} reads {@code event.data()} as an {@code E}, so what
 * runs it asks {@link #includes} first and leaves the snapshot as it was for an event that is none.
 * Internal to the JasperFx libraries; not an API.
 */
public final class EventBaseType {
    /** Null when every event is one: {@code Object}, or a declaration that names no class. */
    private final Class<?> type;

    private EventBaseType(Class<?> type) {
        this.type = type;
    }

    public static EventBaseType of(Class<?> projectionType) {
        Class<?> declared = declaredBy(projectionType);
        return new EventBaseType(declared == Object.class ? null : declared);
    }

    /**
     * The third type argument of {@link SingleStreamProjection}, walking up the hierarchy. Null when the class that
     * extends it passes a type variable on (a generic base class in between), and for any other type.
     */
    public static Class<?> declaredBy(Class<?> projectionType) {
        for (Class<?> c = projectionType; c != null && c != Object.class; c = c.getSuperclass()) {
            Type sup = c.getGenericSuperclass();
            if (sup instanceof ParameterizedType pt && pt.getRawType() == SingleStreamProjection.class) {
                Type e = pt.getActualTypeArguments()[2];
                if (e instanceof Class<?> ec) return ec;
                if (e instanceof ParameterizedType ep && ep.getRawType() instanceof Class<?> raw) return raw;
                return null;
            }
        }
        return null;
    }

    /** False for an event without data too, unless every event is one. */
    public boolean includes(EventEnvelope<?> event) {
        return type == null || type.isInstance(event.data());
    }
}
