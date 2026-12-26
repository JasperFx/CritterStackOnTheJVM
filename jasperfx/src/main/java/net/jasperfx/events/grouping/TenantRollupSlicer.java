package net.jasperfx.events.grouping;

import java.util.List;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.events.StrongTypedIds;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.ProjectionSession;

/**
 * One slice per tenant: the tenant id is the identity, as a {@code String} or as a strong-typed identifier that
 * wraps one. JasperFx's two {@code TenantRollupSlicer} classes as one.
 */
public final class TenantRollupSlicer<S, ID> implements TypedEventSlicer<S, ID>, EventSlicer {
    private final Function<String, ID> wrapper;

    /**
     * @param identityType {@code String}, or a strong-typed identifier wrapping one
     * @throws IllegalArgumentException for any other identity type
     */
    public TenantRollupSlicer(Class<ID> identityType) {
        if (StrongTypedIds.simpleTypeOf(identityType) != String.class) {
            throw new IllegalArgumentException(
                "The tenant id rollup requires either an identifier of type string or a strong typed identifier that wraps a string");
        }
        this.wrapper = tenantId -> StrongTypedIds.wrap(identityType, tenantId);
    }

    @Override
    public void slice(ProjectionSession session, List<EventEnvelope<?>> events, SliceGroup<S, ID> grouping) {
        grouping.addEventsByEnvelope(event -> wrapper.apply(event.tenantId()), events);
    }

    @Override
    public List<Object> slice(List<EventEnvelope<?>> events) {
        var grouping = new SliceGroup<S, ID>(StorageConstants.DEFAULT_TENANT_ID);
        slice(null, events, grouping);
        return List.of(grouping);
    }

    @Override
    public List<Object> slice(EventRange range) {
        var grouping = new SliceGroup<S, ID>(StorageConstants.DEFAULT_TENANT_ID);
        grouping.upstream(range.upstream());
        slice(null, range.events(), grouping);
        return List.of(grouping);
    }
}
