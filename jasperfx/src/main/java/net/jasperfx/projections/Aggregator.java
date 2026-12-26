package net.jasperfx.projections;

import java.util.List;
import net.jasperfx.events.EventEnvelope;

/**
 * Folds events into a document: what a live aggregation and a fetch for writing call. JasperFx's
 * {@code IAggregator<T, TSession>} and {@code IAggregator<T, TId, TSession>} as one, blocking.
 */
public interface Aggregator<S, ID> {
    /** The document after the events, starting from a snapshot that may be null. */
    S build(List<EventEnvelope<?>> events, ProjectionSession session, S snapshot);

    /** The same for a known identity, which is written onto a document the events create. */
    default S build(List<EventEnvelope<?>> events, ProjectionSession session, S snapshot, ID id, IdentitySetter<S, ID> identitySetter) {
        var built = build(events, session, snapshot);
        if (built != null && identitySetter != null) identitySetter.setIdentity(built, id);
        return built;
    }

    Class<ID> identityType();
}
