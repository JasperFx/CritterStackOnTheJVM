package net.jasperfx.events.daemon.highwater;

/** One tenant's reading and what it says against the one before. JasperFx's {@code TenantHighWaterReading}. */
public record TenantHighWaterReading(String tenantId, HighWaterStatistics statistics, HighWaterStatus status) {
}
