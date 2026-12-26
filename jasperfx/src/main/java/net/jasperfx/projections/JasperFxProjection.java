package net.jasperfx.projections;

import java.util.List;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageOperations;

/**
 * A projection in its barest form: it is handed a page of events and the session to write with. JasperFx's
 * {@code IJasperFxProjection<TOperations>}; a lambda in Java.
 *
 * <p>A store hands over its own session, which is a {@link StorageOperations}; a projection written against one
 * store casts it, or extends {@link EventProjectionBase}, which does.
 */
@FunctionalInterface
public interface JasperFxProjection {
    /** Applies the events, in order, through the session. The session's owner commits. */
    void apply(StorageOperations operations, List<EventEnvelope<?>> events);
}
