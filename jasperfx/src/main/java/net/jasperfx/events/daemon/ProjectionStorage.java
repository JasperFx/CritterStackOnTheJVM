package net.jasperfx.events.daemon;

import java.util.Collection;
import java.util.Map;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.projections.IdentitySetter;

/**
 * The storage of one projected document type, as a projection writes to it: what a store wraps around its unit
 * of work for a tenant. JasperFx's {@code IProjectionStorage<TDoc, TId>}, blocking.
 */
public interface ProjectionStorage<S, ID> extends IdentitySetter<S, ID> {
    String tenantId();

    /** Whether calls may come from several threads at once. True unless a store says otherwise. */
    default boolean isThreadSafe() { return true; }

    void hardDelete(S snapshot);

    void unDelete(S snapshot);

    void store(S snapshot);

    void delete(ID identity);

    void hardDelete(S snapshot, String tenantId);

    void unDelete(S snapshot, String tenantId);

    void store(S snapshot, ID id, String tenantId);

    void delete(ID identity, String tenantId);

    /** The stored documents of the identities, by identity; an identity with none is absent. */
    Map<ID, S> loadMany(Collection<ID> identities);

    void storeProjection(S aggregate, EventEnvelope<?> lastEvent, AggregationScope scope);

    void archiveStream(ID sliceId, String tenantId);

    /** The stored document, or null. */
    S load(ID id);

    /** A write deferred by a rebuild, flushed. A store that defers nothing writes as usual. */
    default void storeProjectionForRebuildFlush(S aggregate, EventEnvelope<?> lastEvent, AggregationScope scope, boolean previouslyFlushed) {
        storeProjection(aggregate, lastEvent, scope);
    }

    /** Removes the document by its identity, which a rebuild of one identity needs. */
    default void hardDeleteById(ID identity) {
        throw new UnsupportedOperationException(getClass().getName()
            + " cannot hard delete a projected document by its identity, which a per-identity rebuild needs.");
    }

    /**
     * Writes what an inline projection decided for a document. JasperFx's {@code ApplyInline}.
     *
     * @param snapshot the document after the events; null for a delete
     */
    default void applyInline(S snapshot, ActionType action, ID id, String tenantId) {
        switch (action) {
            case DELETE -> delete(id, tenantId);
            case STORE -> store(snapshot, id, tenantId);
            case HARD_DELETE -> hardDelete(snapshot, tenantId);
            case UN_DELETE_AND_STORE -> {
                unDelete(snapshot, tenantId);
                store(snapshot, id, tenantId);
            }
            case STORE_THEN_SOFT_DELETE -> {
                store(snapshot, id, tenantId);
                delete(id, tenantId);
            }
            default -> {
                // nothing to write
            }
        }
    }
}
