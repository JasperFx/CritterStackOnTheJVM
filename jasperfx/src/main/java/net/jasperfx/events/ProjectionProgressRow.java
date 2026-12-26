package net.jasperfx.events;

import java.time.Instant;

/**
 * One row of a store's projection progression table, as it is stored. JasperFx's {@code ProjectionProgressRow}.
 *
 * @param projectionName the shard's identity, the text of the row's key
 * @param tenantId       the tenant partition, or null for a store-global row
 * @param sequence       the last sequence the shard recorded
 * @param agentStatus    the agent's status at its last lifecycle transition, or null when the store keeps none
 * @param lastHeartbeat  the stored heartbeat, or null
 * @param lastUpdated    when the row was last written, or null where the store cannot say
 */
public record ProjectionProgressRow(
    String projectionName, String tenantId, long sequence, String agentStatus, Instant lastHeartbeat, Instant lastUpdated) {

    public ProjectionProgressRow(String projectionName, String tenantId, long sequence, String agentStatus, Instant lastHeartbeat) {
        this(projectionName, tenantId, sequence, agentStatus, lastHeartbeat, null);
    }

    /** A copy with the time of the row's last write. */
    public ProjectionProgressRow withLastUpdated(Instant lastUpdated) {
        return new ProjectionProgressRow(projectionName, tenantId, sequence, agentStatus, lastHeartbeat, lastUpdated);
    }
}
