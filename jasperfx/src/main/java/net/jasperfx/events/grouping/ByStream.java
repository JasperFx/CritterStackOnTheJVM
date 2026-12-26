package net.jasperfx.events.grouping;

import java.util.List;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.IdentitySource;
import net.jasperfx.projections.ProjectionSession;

/**
 * Groups events by their stream: the slicer of a single-stream projection, inside a slicer that separates the
 * tenants. JasperFx's {@code ByStream<TDoc, TId>}.
 */
public final class ByStream<S, ID> implements TypedEventSlicer<S, ID>, SingleStreamSlicer {
    private final Function<EventEnvelope<?>, ID> identity;

    /** @param identityType {@code UUID}, {@code String}, or a strong-typed identifier wrapping one */
    public ByStream(Class<ID> identityType) {
        this.identity = IdentitySource.forEvents(identityType);
    }

    @Override
    public void slice(ProjectionSession session, List<EventEnvelope<?>> events, SliceGroup<S, ID> grouping) {
        for (var event : events) grouping.addEvent(identity.apply(event), event);
    }
}
