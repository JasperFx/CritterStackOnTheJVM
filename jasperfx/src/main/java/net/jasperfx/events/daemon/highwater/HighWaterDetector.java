package net.jasperfx.events.daemon.highwater;

import java.net.URI;
import java.time.Instant;
import java.util.Collection;

/**
 * Reads where a store's events are. JasperFx's {@code IHighWaterDetector}, the contract between the high-water
 * agent and a store: the store implements it over its sequence and its progression table, and the agent, which
 * the daemon owns, polls it.
 *
 * <p>Every call blocks. A store with tenant-partitioned events overrides the per-tenant members; the defaults
 * answer with the one store-global reading.
 */
public interface HighWaterDetector {
    /**
     * A reading that trusts only the part of the sequence old enough for every transaction that drew from it to
     * have ended.
     */
    HighWaterStatistics detectInSafeZone();

    /** A reading of the sequence as it is now. */
    HighWaterStatistics detect();

    /** The database this detector reads. */
    URI databaseUri();

    /** The highest committed sequence, which is where an operator's advance moves the mark to. */
    default long fetchCommittedHighWaterCeiling() {
        return detect().highestSequence();
    }

    /** Whether this store keeps a mark per tenant partition. */
    default boolean supportsTenantPartitioning() { return false; }

    default HighWaterVector detectForTenants(Collection<String> tenantIds) {
        return HighWaterVector.forGlobal(detect());
    }

    default HighWaterVector detectInSafeZoneForTenants(Collection<String> tenantIds) {
        return HighWaterVector.forGlobal(detectInSafeZone());
    }

    /** Records a tenant's mark. Does nothing in a store that keeps none per tenant. */
    default void markHighWaterForTenant(String tenantId, long sequence) {
    }

    /** Records a tenant's mark with the database's time of the reading. */
    default void markHighWaterForTenant(String tenantId, long sequence, Instant timestamp) {
        markHighWaterForTenant(tenantId, sequence);
    }
}
