package net.jasperfx.events.daemon;

/** How many identities one shard has parked for a tenant. */
public record ParkedShardCount(String projectionName, int projectionVersion, String shardKey, String tenantId, int count) {
}
