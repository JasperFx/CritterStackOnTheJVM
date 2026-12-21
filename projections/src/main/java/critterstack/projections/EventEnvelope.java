package critterstack.projections;

import java.time.Instant;
import java.util.UUID;

/**
 * An event with its metadata: the JVM counterpart of JasperFx's {@code IEvent<T>}. Projections receive this, and a
 * conventional method may take it (or its data alone, or the data plus the envelope).
 */
public interface EventEnvelope<T> {
    T data();
    long version();
    long sequence();
    UUID streamId();
    String streamKey();
    String tenantId();
    Instant timestamp();

    static <T> EventEnvelope<T> of(T data, long version, long sequence, UUID streamId) {
        return new Envelope<>(data, version, sequence, streamId, null, "*DEFAULT*", Instant.EPOCH);
    }
}
