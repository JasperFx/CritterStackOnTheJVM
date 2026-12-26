package net.jasperfx.projections;

import java.time.Instant;
import java.util.Objects;

/**
 * A request to remove a slice index's rows that are both below a sequence and older than a time. JasperFx's
 * {@code SliceIndexPruneRequest}.
 *
 * @param projectionName    the projection whose index is pruned
 * @param projectionVersion the projection's version
 * @param tenantId          the tenant partition, or null for store-global
 * @param deleteThrough     the highest sequence that may go
 * @param olderThan         only rows written before this time go
 */
public record SliceIndexPruneRequest(
    String projectionName, int projectionVersion, String tenantId, long deleteThrough, Instant olderThan) {

    public SliceIndexPruneRequest {
        Objects.requireNonNull(projectionName, "projectionName");
        Objects.requireNonNull(olderThan, "olderThan");
    }

    /** A request for version 1 of a projection, across the store. */
    public SliceIndexPruneRequest(String projectionName, long deleteThrough, Instant olderThan) {
        this(projectionName, 1, null, deleteThrough, olderThan);
    }
}
