package net.jasperfx.events.grouping;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.jasperfx.events.EventEnvelope;

/** The events of one tenant within a page. JasperFx's {@code TenantGroup}. */
public record TenantGroup(String tenantId, List<EventEnvelope<?>> events) {
    public TenantGroup {
        events = List.copyOf(events);
    }

    /** The events by tenant, the tenants in the order they first appear and each tenant's events in page order. */
    public static List<TenantGroup> byTenant(List<? extends EventEnvelope<?>> events) {
        var byTenant = new LinkedHashMap<String, List<EventEnvelope<?>>>();
        for (var event : events) byTenant.computeIfAbsent(event.tenantId(), key -> new ArrayList<>()).add(event);

        var groups = new ArrayList<TenantGroup>(byTenant.size());
        byTenant.forEach((tenantId, tenantEvents) -> groups.add(new TenantGroup(tenantId, tenantEvents)));
        return groups;
    }
}
