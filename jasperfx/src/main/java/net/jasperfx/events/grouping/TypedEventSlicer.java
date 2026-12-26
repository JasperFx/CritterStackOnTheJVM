package net.jasperfx.events.grouping;

import java.util.List;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.projections.ProjectionSession;

/**
 * Puts the events of one tenant into the slices of a group. JasperFx's {@code IEventSlicer<TDoc, TId>} and
 * {@code IEventSlicer<TDoc, TId, TQuerySession>}: one interface here, with a session that is null for a slicer
 * that reads nothing.
 */
@FunctionalInterface
public interface TypedEventSlicer<S, ID> {
    void slice(ProjectionSession session, List<EventEnvelope<?>> events, SliceGroup<S, ID> grouping);
}
