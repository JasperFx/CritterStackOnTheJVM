package net.jasperfx.events.daemon;

import java.util.List;
import net.jasperfx.events.AggregateEventSlice;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.grouping.EventSlicer;
import net.jasperfx.events.grouping.SliceGroup;
import net.jasperfx.projections.AsyncOptions;
import net.jasperfx.projections.IdentitySetter;
import net.jasperfx.projections.ProjectionSession;
import net.jasperfx.projections.SnapshotAction;

/**
 * What the daemon's aggregation runner calls on a projection that builds documents from slices. JasperFx's
 * {@code IAggregationProjection<TDoc, TId, TOperations, TQuerySession>}, blocking, with the session and the
 * operations as the contracts {@link ProjectionSession} and {@link StorageOperations}.
 */
public interface AggregationProjection<S, ID> {
    /** Raises events and publishes messages for a slice that was applied. */
    void raiseSideEffects(StorageOperations operations, AggregateEventSlice<S> slice);

    /** The same with the document's identity, for a document that does not hold its own. */
    default void raiseSideEffects(StorageOperations operations, ID id, AggregateEventSlice<S> slice) {
        raiseSideEffects(operations, slice);
    }

    AggregationScope scope();

    /** Whether any of the events is of a type that deletes the document. */
    boolean matchesAnyDeleteType(List<? extends EventEnvelope<?>> events);

    S applyMetadata(S aggregate, EventEnvelope<?> event);

    /** Applies a slice's events to the snapshot and says what to do with the result. */
    SnapshotAction<S> determineAction(
        ProjectionSession session, S snapshot, ID identity, IdentitySetter<S, ID> identitySetter, List<EventEnvelope<?>> events);

    List<Class<?>> allEventTypes();

    String name();

    /**
     * Applies the events' metadata and the identity to a document that is to be stored.
     *
     * @return the document, or null when there was none
     */
    S tryApplyMetadata(List<? extends EventEnvelope<?>> events, S aggregate, ID id, IdentitySetter<S, ID> identitySetter);

    AsyncOptions options();

    EventSlicer buildSlicer(ProjectionSession session);

    default void startBatch() {
    }

    default void endBatch() {
    }

    /** Reads what a tenant's slices refer to, before they are applied. */
    void enrichEvents(SliceGroup<S, ID> group, ProjectionSession session);
}
