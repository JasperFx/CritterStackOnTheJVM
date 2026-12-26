package net.jasperfx.events.grouping;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.ProjectionSession;

/**
 * Slices every tenant's events together, into one group of the default tenant. JasperFx's
 * {@code AcrossTenantSlicer}.
 */
public final class AcrossTenantSlicer<S, ID> implements EventSlicer {
    private final ProjectionSession session;
    private final TypedEventSlicer<S, ID> inner;

    public AcrossTenantSlicer(ProjectionSession session, TypedEventSlicer<S, ID> inner) {
        this.session = session;
        this.inner = Objects.requireNonNull(inner, "inner");
    }

    @Override
    public List<Object> slice(List<EventEnvelope<?>> events) {
        var grouping = new SliceGroup<S, ID>(StorageConstants.DEFAULT_TENANT_ID);
        inner.slice(session, new ArrayList<>(events), grouping);
        return List.of(grouping);
    }

    @Override
    public List<Object> slice(EventRange range) {
        var grouping = new SliceGroup<S, ID>(StorageConstants.DEFAULT_TENANT_ID);
        grouping.upstream(range.upstream());
        inner.slice(session, new ArrayList<>(range.events()), grouping);
        return List.of(grouping);
    }
}
