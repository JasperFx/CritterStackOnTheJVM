package net.jasperfx.events.daemon;

import java.util.UUID;
import net.jasperfx.projections.ShardName;

/**
 * A shard paused where it would have parked: so many identities failed that the fault looks like the
 * projection's and not the data's, or parking more would pass the shard's limit.
 */
public class ParkedLimitReachedException extends RuntimeException implements EventFailureContext {
    private final ShardName shard;
    private final ApplyEventException firstFailure;

    public ParkedLimitReachedException(ShardName shard, String message, ApplyEventException firstFailure) {
        super("Shard '" + shard.identity() + "' paused instead of parking: " + message, firstFailure);
        this.shard = shard;
        this.firstFailure = firstFailure;
    }

    public ShardName shard() { return shard; }

    /** The first failure among the identities that would have been parked, or null. */
    public ApplyEventException firstFailure() { return firstFailure; }

    @Override
    public ShardFailureCategory category() { return ShardFailureCategory.PARKED_LIMIT_REACHED; }

    @Override
    public long sequence() { return firstFailure == null ? 0 : firstFailure.event().sequence(); }

    @Override
    public String eventTypeName() { return firstFailure == null ? null : firstFailure.event().eventTypeName(); }

    @Override
    public UUID eventId() { return firstFailure == null ? null : firstFailure.event().id(); }

    @Override
    public UUID streamId() { return firstFailure == null ? null : firstFailure.event().streamId(); }

    @Override
    public String streamKey() {
        if (firstFailure == null) return null;
        var key = firstFailure.event().streamKey();
        return key == null || key.isEmpty() ? null : key;
    }

    @Override
    public String tenantId() { return firstFailure == null ? null : firstFailure.event().tenantId(); }

    @Override
    public Long version() { return firstFailure == null ? null : firstFailure.event().version(); }
}
