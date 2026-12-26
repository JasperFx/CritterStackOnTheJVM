package net.jasperfx.projections;

import java.util.List;
import net.jasperfx.events.daemon.AggregationScope;

/**
 * What a store reads off a projection that builds a document from events. JasperFx's
 * {@code IAggregateProjection}; the natural key definitions arrive with natural keys.
 */
public interface AggregateProjection {
    Class<?> identityType();

    Class<?> aggregateType();

    ProjectionLifecycle lifecycle();

    AggregationScope scope();

    int version();

    /** The event types the projection reads; empty when it reads every event. */
    List<Class<?>> allEventTypes();

    AsyncOptions options();
}
