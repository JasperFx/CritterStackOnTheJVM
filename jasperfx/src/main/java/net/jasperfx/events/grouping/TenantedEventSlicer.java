package net.jasperfx.events.grouping;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.projections.AggregateCacheSource;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.ProjectionSession;
import net.jasperfx.projections.TenantedProjectionSession;

/**
 * Separates a page's events by tenant and slices each tenant's events into a group of its own. JasperFx's two
 * {@code TenantedEventSlicer} classes, with and without a session, as one.
 */
public final class TenantedEventSlicer<S, ID> implements EventSlicer {
    private final ProjectionSession session;
    private final TypedEventSlicer<S, ID> inner;
    private boolean forceSingleTenancy;

    /** For a slicer that reads nothing. */
    public TenantedEventSlicer(TypedEventSlicer<S, ID> inner) {
        this(null, inner);
    }

    /**
     * @param session the session the inner slicer reads with; when it is a {@link TenantedProjectionSession},
     *                each tenant's events are sliced with that tenant's session
     */
    public TenantedEventSlicer(ProjectionSession session, TypedEventSlicer<S, ID> inner) {
        this.session = session;
        this.inner = Objects.requireNonNull(inner, "inner");
    }

    /** Whether every event is treated as the default tenant's, whatever tenant it carries. */
    public boolean forceSingleTenancy() { return forceSingleTenancy; }

    public TenantedEventSlicer<S, ID> forceSingleTenancy(boolean forceSingleTenancy) {
        this.forceSingleTenancy = forceSingleTenancy;
        return this;
    }

    @Override
    public List<Object> slice(List<EventEnvelope<?>> events) {
        return slice(events, null);
    }

    @Override
    public List<Object> slice(EventRange range) {
        return slice(range.events(), range.upstream());
    }

    private List<Object> slice(List<EventEnvelope<?>> events, List<AggregateCacheSource> upstream) {
        var byTenant = forceSingleTenancy
            ? List.of(new TenantGroup(StorageConstants.DEFAULT_TENANT_ID, events))
            : TenantGroup.byTenant(events);

        var groups = new ArrayList<Object>(byTenant.size());
        for (var tenantGroup : byTenant) {
            var group = new SliceGroup<S, ID>(tenantGroup.tenantId());
            if (upstream != null) group.upstream(upstream);

            var tenantSession = session instanceof TenantedProjectionSession tenanted
                ? tenanted.forTenant(tenantGroup.tenantId())
                : session;
            inner.slice(tenantSession, new ArrayList<>(tenantGroup.events()), group);
            groups.add(group);
        }
        return groups;
    }
}
