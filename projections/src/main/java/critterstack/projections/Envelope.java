package critterstack.projections;

import java.time.Instant;
import java.util.UUID;

/** The plain implementation of {@link EventEnvelope}. */
public record Envelope<T>(T data, long version, long sequence, UUID streamId, String streamKey, String tenantId, Instant timestamp)
        implements EventEnvelope<T> {
}
