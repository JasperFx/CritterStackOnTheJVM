package net.jasperfx.projections;

/** One row of a slice index: an event's sequence went to an identity of a tenant. JasperFx's {@code SliceIndexEntry}. */
public record SliceIndexEntry(String tenantId, Object identity, long sequence) {
}
