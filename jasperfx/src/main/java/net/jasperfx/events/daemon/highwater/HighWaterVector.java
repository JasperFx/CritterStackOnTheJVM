package net.jasperfx.events.daemon.highwater;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The readings of one detection across a store's tenant partitions: one for each tenant asked for, and the
 * store-global one when there is one. JasperFx's {@code HighWaterVector}.
 */
public final class HighWaterVector {
    private final Map<String, HighWaterStatistics> byTenant = new LinkedHashMap<>();
    private final HighWaterStatistics global;

    public HighWaterVector(Iterable<HighWaterStatistics> statistics) {
        HighWaterStatistics found = null;
        for (var stat : statistics) {
            if (stat.tenantId() == null) {
                found = stat;
            } else {
                byTenant.put(stat.tenantId(), stat);
            }
        }
        this.global = found;
    }

    /** The store-global reading, or null. */
    public HighWaterStatistics global() { return global; }

    /** The per-tenant readings. */
    public Collection<HighWaterStatistics> tenantStatistics() { return Collections.unmodifiableCollection(byTenant.values()); }

    public int tenantCount() { return byTenant.size(); }

    /** The reading of one tenant, or null when the vector has none for it. */
    public HighWaterStatistics statisticsFor(String tenantId) { return byTenant.get(tenantId); }

    /**
     * The mark a shard of the tenant may read up to: the tenant's own, the store-global one for a null tenant,
     * or null when the vector has no reading for it.
     */
    public Long ceilingFor(String tenantId) {
        if (tenantId == null) return global == null ? null : global.currentMark();
        var stat = byTenant.get(tenantId);
        return stat == null ? null : stat.currentMark();
    }

    /** A vector of the one store-global reading. The reading's tenant is cleared. */
    public static HighWaterVector forGlobal(HighWaterStatistics global) {
        global.tenantId(null);
        return new HighWaterVector(java.util.List.of(global));
    }
}
