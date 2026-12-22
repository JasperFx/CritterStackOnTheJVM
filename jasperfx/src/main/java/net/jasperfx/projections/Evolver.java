package net.jasperfx.projections;

import net.jasperfx.events.EventEnvelope;

import java.util.Set;

/**
 * Applies events to state. Implemented by hand ({@link SingleStreamProjection#evolve}) or generated at compile time
 * from conventional methods by the KSP processor. Dispatch must not allocate.
 *
 * @param <S> the document / aggregate type
 */
public interface Evolver<S> {
    /** {@code null} snapshot: no document yet. Returns {@code null} to delete it. */
    S evolve(S snapshot, Object id, EventEnvelope<?> event);

    /** The event types this evolver handles; empty means "every event" (the store cannot filter). */
    Set<Class<?>> handledEventTypes();
}
