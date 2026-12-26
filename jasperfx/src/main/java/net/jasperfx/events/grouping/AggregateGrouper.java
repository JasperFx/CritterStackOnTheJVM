package net.jasperfx.events.grouping;

import java.util.List;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.projections.ProjectionSession;

/**
 * A grouping rule of the application's own, which may read documents to find where an event goes. JasperFx's
 * {@code IJasperFxAggregateGrouper<TId, TQuerySession>}; a lambda takes the place of the form that takes a
 * function.
 */
@FunctionalInterface
public interface AggregateGrouper<ID> {
    void group(ProjectionSession session, List<EventEnvelope<?>> events, EventGrouping<ID> grouping);
}
