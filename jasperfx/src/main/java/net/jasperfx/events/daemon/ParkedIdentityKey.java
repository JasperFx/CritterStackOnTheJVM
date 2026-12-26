package net.jasperfx.events.daemon;

/** The key of a parked identity's row. */
public record ParkedIdentityKey(String projectionName, int projectionVersion, String shardKey, String tenantId, String identityText) {
}
