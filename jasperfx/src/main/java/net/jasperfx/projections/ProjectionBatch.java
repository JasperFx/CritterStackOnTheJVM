package net.jasperfx.projections;

import net.jasperfx.events.Event;
import net.jasperfx.events.MessageMetadata;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.daemon.ParkedIdentity;
import net.jasperfx.events.daemon.ParkedIdentityKey;

/**
 * The writes of one page of a shard, committed together with the shard's progress: what a store hands the
 * daemon for each range. JasperFx's {@code IProjectionBatch} and {@code IProjectionBatch<TOperations,
 * TQuerySession>}, blocking.
 */
public interface ProjectionBatch extends AutoCloseable {
    /** Commits the batch. */
    void execute();

    void quickAppendEventWithVersion(StreamAction action, Event<?> event);

    void updateStreamVersion(StreamAction action);

    void quickAppendEvents(StreamAction action);

    /** Publishes a message from a slice's side effects, with the batch. */
    void publishMessage(Object message, String tenantId);

    default void publishMessage(Object message, MessageMetadata metadata) {
        publishMessage(message, metadata.tenantId());
    }

    void recordProgress(EventRange range);

    /** The session the projections of a tenant write through. */
    StorageOperations sessionForTenant(String tenantId);

    default void parkIdentity(ParkedIdentity parked) {
        throw new UnsupportedOperationException(getClass().getName() + " does not park projection identities.");
    }

    default void unparkIdentity(ParkedIdentityKey key) {
        throw new UnsupportedOperationException(getClass().getName() + " does not park projection identities.");
    }

    default void appendSliceIndex(SliceIndexRows rows) {
        throw new UnsupportedOperationException(getClass().getName() + " does not write projection slice indexes.");
    }

    @Override
    void close();
}
