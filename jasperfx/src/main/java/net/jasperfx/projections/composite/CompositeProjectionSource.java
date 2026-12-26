package net.jasperfx.projections.composite;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.ShardRole;
import net.jasperfx.projections.AsyncShard;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.InlineProjection;
import net.jasperfx.projections.JasperFxProjection;
import net.jasperfx.projections.ProjectionBase;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.ProjectionSource;
import net.jasperfx.projections.ProjectionVersion;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.SubscriptionType;

/**
 * Makes a bare {@link JasperFxProjection} a member of a composite projection. JasperFx's
 * {@code CompositeProjectionSource}, with what its execution does to a range ({@link #processRange}).
 *
 * <p>A projection that is a {@link ProjectionBase} hands this source its options and its published types, so a
 * rebuild of the composite clears what the member wrote. Its name and version are not taken over: they make the
 * member's shard name, and changing them would orphan the member's progress.
 */
public class CompositeProjectionSource extends ProjectionBase implements ProjectionSource {
    private final JasperFxProjection projection;

    public CompositeProjectionSource(JasperFxProjection projection) {
        this.projection = Objects.requireNonNull(projection, "projection");
        lifecycle(ProjectionLifecycle.ASYNC);
        name(projection.getClass().getSimpleName());

        version(1);
        var declared = projection.getClass().getAnnotation(ProjectionVersion.class);
        if (declared != null) version(declared.value());

        if (projection instanceof ProjectionBase source) {
            replaceOptions(source.options());
            for (var publishedType : source.publishedTypes()) registerPublishedType(publishedType);
        }

        options().deleteTablesPublishedBy(projection);
        // a bare projection names the documents it writes by implementing PublishesTypes
        options().deleteTypesPublishedBy(projection);
    }

    /** The projection this source stands in for. */
    public JasperFxProjection inner() { return projection; }

    @Override
    public SubscriptionType type() { return SubscriptionType.EVENT_PROJECTION; }

    @Override
    public List<ShardName> shardNames() {
        return List.of(new ShardName(name(), ShardName.ALL, version()));
    }

    @Override
    public Class<?> implementationType() { return projection.getClass(); }

    @Override
    public List<AsyncShard> shards() {
        return List.of(new AsyncShard(options(), ShardRole.PROJECTION, new ShardName(name(), ShardName.ALL, version()), this, this));
    }

    /** @throws UnsupportedOperationException always: a member of a composite runs asynchronously */
    @Override
    public InlineProjection buildForInline() {
        throw new UnsupportedOperationException(getClass().getSimpleName() + " does not support inline execution");
    }

    /**
     * What the member does with a range of its composite: each tenant's events are applied through a session
     * of the composite's batch for that tenant, which is closed afterwards. The batch is the composite's and is
     * left open. A range with no batch is passed over.
     */
    public void processRange(EventRange range) {
        var batch = range.activeBatch();
        if (batch == null) return;

        var byTenant = new LinkedHashMap<String, List<EventEnvelope<?>>>();
        for (var event : range.events()) byTenant.computeIfAbsent(event.tenantId(), key -> new ArrayList<>()).add(event);

        for (var tenant : byTenant.entrySet()) {
            try (var session = batch.sessionForTenant(tenant.getKey())) {
                projection.apply(session, tenant.getValue());
            }
        }
    }
}
