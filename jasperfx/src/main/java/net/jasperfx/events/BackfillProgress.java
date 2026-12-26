package net.jasperfx.events;

/**
 * Where a backfill stands after one page, for one tenant. JasperFx's {@code BackfillProgress}.
 *
 * @param tenantId  the tenant the page was read for, or null for a store that keeps one sequence
 * @param sequence  the sequence of the last event the page read
 * @param visited   how many events the backfill has read so far
 * @param applied   how many of them it applied
 * @param completed whether the backfill has reached its ceiling for the tenant
 */
public record BackfillProgress(String tenantId, long sequence, long visited, long applied, boolean completed) {
}
