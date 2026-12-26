package net.jasperfx.events.daemon;

/** How many dead letters one shard has. JasperFx's {@code DeadLetterShardCount}. */
public record DeadLetterShardCount(String projectionName, String shardKey, long count, String tenantId) {
    public DeadLetterShardCount(String projectionName, String shardKey, long count) {
        this(projectionName, shardKey, count, null);
    }
}
