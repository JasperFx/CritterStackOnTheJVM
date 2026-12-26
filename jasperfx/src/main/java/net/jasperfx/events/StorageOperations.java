package net.jasperfx.events;

import net.jasperfx.events.daemon.ProjectionStorage;
import net.jasperfx.projections.ProjectionSession;

/**
 * What a store hands a projection that writes: a session that also gives the storage of a projected document
 * type and the sink for published messages. JasperFx's {@code IStorageOperations}; a store's session for
 * projections implements it.
 */
public interface StorageOperations extends ProjectionSession, AutoCloseable {
    /** The storage of a projected document type for a tenant. */
    <S, ID> ProjectionStorage<S, ID> fetchProjectionStorage(Class<S> documentType, String tenantId);

    /** Whether inline projections run their side effects. */
    boolean enableSideEffectsOnInlineProjections();

    /** The sink for messages published from side effects, started at the first call. */
    MessageSink messageSink();

    /** Where the events this session appended end, once it has saved; null before that or when it appended none. */
    default EventStorePosition lastAppendedPosition() { return null; }

    @Override
    void close();
}
