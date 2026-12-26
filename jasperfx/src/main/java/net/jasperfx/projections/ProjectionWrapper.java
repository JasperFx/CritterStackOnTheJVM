package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import net.jasperfx.events.ShardRole;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.EventEnvelope;

/**
 * Makes a bare {@link JasperFxProjection} a {@link ProjectionSource}: one shard under the projection's name, the
 * projection's version, and an inline form that hands it the events of a save. JasperFx's
 * {@code ProjectionWrapper<TOperations, TQuerySession>}.
 *
 * <p>A projection that is a {@link ProjectionBase} hands the wrapper its name, version, options, event filter and
 * published types, so what its author declared holds through the wrapper. The execution the daemon runs is built
 * by the daemon from {@link #inner()}.
 */
public class ProjectionWrapper extends ProjectionBase implements ProjectionSource, ProjectionWrapping, InlineProjection {
    private final JasperFxProjection projection;
    private final SubscriptionType type;

    public ProjectionWrapper(JasperFxProjection projection, ProjectionLifecycle lifecycle) {
        this.projection = Objects.requireNonNull(projection, "projection");
        lifecycle(lifecycle);
        name(projection.getClass().getSimpleName());

        version(1);
        var declared = projection.getClass().getAnnotation(ProjectionVersion.class);
        if (declared != null) version(declared.value());

        this.type = projection instanceof SubscriptionSource source ? source.type() : SubscriptionType.EVENT_PROJECTION;

        if (projection instanceof ProjectionBase source) {
            name(source.name());
            version(source.version());
            replaceOptions(source.options());

            filterIncomingEventsOnStreamType(source.streamType());
            for (var eventType : source.includedEventTypes()) includeType(eventType);
            includeArchivedEvents(source.includeArchivedEvents());

            for (var publishedType : source.publishedTypes()) registerPublishedType(publishedType);
        }

        options().deleteTablesPublishedBy(projection);
        // a bare projection names the documents it writes by implementing PublishesTypes
        options().deleteTypesPublishedBy(projection);
    }

    /** The projection this wrapper stands in for. */
    public JasperFxProjection inner() { return projection; }

    @Override
    public Object innerProjection() { return projection; }

    @Override
    public void apply(StorageOperations operations, List<StreamAction> streams) {
        var events = new ArrayList<EventEnvelope<?>>();
        for (var stream : streams) events.addAll(stream.events());
        projection.apply(operations, events);
    }

    @Override
    public SubscriptionType type() { return type; }

    @Override
    public List<ShardName> shardNames() {
        return List.of(ShardName.compose(name(), version()));
    }

    @Override
    public Class<?> implementationType() { return projection.getClass(); }

    @Override
    public List<AsyncShard> shards() {
        return List.of(new AsyncShard(options(), ShardRole.PROJECTION, ShardName.compose(name(), version()), this, this));
    }

    @Override
    public InlineProjection buildForInline() { return this; }

    @Override
    public String toString() {
        return projection + ", name: " + name() + ", version: " + version();
    }
}
