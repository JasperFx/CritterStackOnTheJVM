package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.daemon.DaemonSettings;
import net.jasperfx.events.daemon.ErrorHandlingOptions;
import net.jasperfx.projections.composite.CompositeProjection;

/**
 * The projections and subscriptions a store is configured with, and the daemon's settings. JasperFx's
 * {@code ProjectionGraph<TProjection, TOperations, TQuerySession>}; a store's own projection options extend it.
 *
 * <p>A projection is registered in one of two forms, under two method names so that a class that is both is never
 * ambiguous in Java:
 * <ul>
 *   <li>{@link #add(ProjectionSource, ProjectionLifecycle)} takes a projection that describes itself: a
 *       multi-stream projection, an event projection, a composite. JasperFx's {@code Register} and
 *       {@code Add(source)}.</li>
 *   <li>{@link #addProjection(JasperFxProjection, ProjectionLifecycle)} takes a bare projection, which may be a
 *       lambda, and wraps it in a {@link ProjectionWrapper}. JasperFx's {@code Add(projection)}.</li>
 * </ul>
 *
 * <p>The list of projections is replaced as a whole on each registration and never changed in place, so a reader
 * that took {@link #all()} keeps a consistent view while a projection is added. Live aggregators and the
 * discovery of generated evolvers are not here: live aggregation is the store's.
 */
public abstract class ProjectionGraph extends DaemonSettings {
    private final EventRegistry events;
    private final Object registrationLock = new Object();
    private final ErrorHandlingOptions rebuildErrors = new ErrorHandlingOptions();
    private final ErrorHandlingOptions errors = ErrorHandlingOptions.forContinuousRuns();
    private volatile List<ProjectionSource> all = List.of();
    private volatile List<SubscriptionSource> subscriptions = List.of();
    private volatile Map<String, AsyncShard> asyncShards;

    protected ProjectionGraph(EventRegistry events, String otelPrefix) {
        super(otelPrefix);
        this.events = Objects.requireNonNull(events, "events");
    }

    /** What a rebuild does with a failure: it pauses on every one unless changed. */
    public ErrorHandlingOptions rebuildErrors() { return rebuildErrors; }

    /**
     * What a continuous run does with a failure. JasperFx's own default skips apply errors, serialization errors
     * and unknown events; a store sets its own on top (Marten 10 parks the first two).
     */
    public ErrorHandlingOptions errors() { return errors; }

    /** The registered projections, as one list that is never changed after it is handed out. */
    public List<ProjectionSource> all() { return all; }

    /** The registered subscriptions, as one list that is never changed after it is handed out. */
    public List<SubscriptionSource> subscriptions() { return subscriptions; }

    /** Publishes a new {@link #all()} with the source appended. */
    protected void appendProjectionSource(ProjectionSource source) {
        Objects.requireNonNull(source, "source");
        synchronized (registrationLock) {
            var next = new ArrayList<ProjectionSource>(all.size() + 1);
            next.addAll(all);
            next.add(source);
            all = List.copyOf(next);
        }
    }

    /** Publishes a new {@link #subscriptions()} with the subscription appended. */
    protected void registerSubscription(SubscriptionSource subscription) {
        Objects.requireNonNull(subscription, "subscription");
        synchronized (registrationLock) {
            var next = new ArrayList<SubscriptionSource>(subscriptions.size() + 1);
            next.addAll(subscriptions);
            next.add(subscription);
            subscriptions = List.copyOf(next);
        }
    }

    /** Called with each projection source registered through {@link #add}, before it joins {@link #all()}. */
    protected abstract void onAddProjection(Object projection);

    // ---- registering

    /** Registers a bare projection under the simple name of its class. */
    public void addProjection(JasperFxProjection projection, ProjectionLifecycle lifecycle) {
        addProjection(projection, lifecycle, null, null);
    }

    /**
     * Registers a bare projection.
     *
     * @param lifecycle {@link ProjectionLifecycle#INLINE} or {@link ProjectionLifecycle#ASYNC}
     * @param projectionName the projection's name in the daemon, or null for the default; ignored for a projection
     *                       that is a {@link ProjectionSource}, which names itself
     * @param asyncConfiguration changes the options of the projection's shards, or null
     * @throws IllegalArgumentException when the lifecycle is {@link ProjectionLifecycle#LIVE} and the projection
     *                                  is not an {@link Aggregator}
     */
    public void addProjection(
        JasperFxProjection projection, ProjectionLifecycle lifecycle, String projectionName, Consumer<AsyncOptions> asyncConfiguration) {
        Objects.requireNonNull(projection, "projection");
        Objects.requireNonNull(lifecycle, "lifecycle");

        if (lifecycle == ProjectionLifecycle.LIVE && !(projection instanceof Aggregator<?, ?>)) {
            throw new IllegalArgumentException("LIVE cannot be used for a JasperFxProjection");
        }

        if (projection instanceof ProjectionBase base) {
            base.assembleAndAssertValidity();
            base.lifecycle(lifecycle);
            for (var eventType : base.includedEventTypes()) events.addEventType(eventType);
        }

        if (projection instanceof ProjectionSource source) {
            if (asyncConfiguration != null) asyncConfiguration.accept(source.options());
            appendProjectionSource(source);
        } else {
            var wrapper = new ProjectionWrapper(projection, lifecycle);
            if (projectionName != null && !projectionName.isEmpty()) wrapper.name(projectionName);
            if (asyncConfiguration != null) asyncConfiguration.accept(wrapper.options());
            appendProjectionSource(wrapper);
        }
    }

    /** Registers a projection that describes itself. */
    public void add(ProjectionSource source, ProjectionLifecycle lifecycle) {
        add(source, lifecycle, null);
    }

    /**
     * Registers a projection that describes itself.
     *
     * @param asyncConfiguration changes the options of the projection's shards, or null
     * @throws InvalidProjectionException when the projection cannot run as configured
     */
    public void add(ProjectionSource source, ProjectionLifecycle lifecycle, Consumer<AsyncOptions> asyncConfiguration) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(lifecycle, "lifecycle");

        if (source instanceof ProjectionBase base) {
            base.assembleAndAssertValidity();
            base.lifecycle(lifecycle);
        }

        onAddProjection(source);

        if (asyncConfiguration != null) asyncConfiguration.accept(source.options());
        appendProjectionSource(source);
    }

    // ---- what is registered

    /** Whether anything runs in the daemon: an asynchronous projection or a subscription. */
    public boolean hasAnyAsyncProjections() {
        for (var source : all) {
            if (source.lifecycle() == ProjectionLifecycle.ASYNC) return true;
        }
        return !subscriptions.isEmpty();
    }

    /** Whether anything is registered at all. */
    public boolean isActive() {
        return !all.isEmpty() || !subscriptions.isEmpty();
    }

    /** The aggregate types of the registered aggregate projections, once each. */
    public List<Class<?>> allAggregateTypes() {
        var types = new LinkedHashSet<Class<?>>();
        for (var source : all) {
            if (source instanceof AggregateProjection aggregate) types.add(aggregate.aggregateType());
        }
        return List.copyOf(types);
    }

    /**
     * The aggregate projection that builds the document type, registered on its own or as a member of a
     * composite; null when there is none.
     */
    public AggregateProjection tryFindAggregate(Class<?> documentType) {
        var sources = all;
        for (var source : sources) {
            if (source instanceof AggregateProjection aggregate && aggregate.aggregateType() == documentType) return aggregate;
        }
        for (var source : sources) {
            if (source instanceof CompositeProjection composite && composite.publishedTypes().contains(documentType)) {
                for (var child : composite.allChildren()) {
                    if (child instanceof AggregateProjection aggregate && aggregate.aggregateType() == documentType) return aggregate;
                }
                return null;
            }
        }
        return null;
    }

    /** Every aggregate projection: the ones registered on their own, then the members of composites at any depth. */
    public List<AggregateProjection> allAggregateProjections() {
        var sources = all;
        var found = new LinkedHashSet<AggregateProjection>();
        for (var source : sources) {
            if (source instanceof AggregateProjection aggregate) found.add(aggregate);
        }
        for (var source : sources) {
            if (source instanceof CompositeProjection composite) collectAggregateMembers(composite, found);
        }
        return List.copyOf(found);
    }

    private static void collectAggregateMembers(CompositeProjection composite, LinkedHashSet<AggregateProjection> found) {
        for (var child : composite.allChildren()) {
            if (child instanceof AggregateProjection aggregate) found.add(aggregate);
            if (child instanceof CompositeProjection nested) collectAggregateMembers(nested, found);
        }
    }

    /** The names of every projection and subscription, each in single quotes, for a message. */
    public List<String> allProjectionNames() {
        var names = new ArrayList<String>();
        for (var source : all) names.add("'" + source.name() + "'");
        for (var subscription : subscriptions) names.add("'" + subscription.name() + "'");
        return names;
    }

    /** The document types written by the projections that are kept: every lifecycle but live. */
    public List<Class<?>> allPublishedTypes() {
        var types = new LinkedHashSet<Class<?>>();
        for (var source : all) {
            if (source.lifecycle() != ProjectionLifecycle.LIVE) types.addAll(source.publishedTypes());
        }
        return List.copyOf(types);
    }

    /**
     * The asynchronous shards whose projection writes the document type.
     *
     * @throws IllegalStateException before {@link #assertValidity(Object)}
     */
    public List<ShardName> asyncShardsPublishingType(Class<?> aggregationType) {
        var names = new ArrayList<String>();
        for (var source : all) {
            if (source.lifecycle() == ProjectionLifecycle.ASYNC && source.publishedTypes().contains(aggregationType)) {
                names.add(source.name());
            }
        }
        var shards = new ArrayList<ShardName>();
        for (var shard : registeredAsyncShards().values()) {
            if (names.contains(shard.name().name())) shards.add(shard.name());
        }
        return shards;
    }

    /**
     * The asynchronous shard of that identity ({@link ShardName#identity()}), or null.
     *
     * @throws IllegalStateException before {@link #assertValidity(Object)}
     */
    public AsyncShard tryFindAsyncShard(String shardIdentity) {
        return registeredAsyncShards().get(shardIdentity);
    }

    /** The projection of that name, whatever the case of its letters, or null. */
    public ProjectionSource tryFindProjection(String projectionName) {
        for (var source : all) {
            if (source.name().equalsIgnoreCase(projectionName)) return source;
        }
        return null;
    }

    /** The subscription of that name, whatever the case of its letters, or null. */
    public SubscriptionSource tryFindSubscription(String subscriptionName) {
        for (var subscription : subscriptions) {
            if (subscription.name().equalsIgnoreCase(subscriptionName)) return subscription;
        }
        return null;
    }

    /**
     * Every shard the daemon runs: the shards of the asynchronous projections, then of the subscriptions.
     *
     * @throws IllegalStateException before {@link #assertValidity(Object)}
     */
    public List<AsyncShard> allShards() {
        return List.copyOf(registeredAsyncShards().values());
    }

    /**
     * The names of the shards the daemon can start. A composite is one shard: a member runs inside its composite
     * and cannot be started alone.
     *
     * @throws IllegalStateException before {@link #assertValidity(Object)}
     */
    public List<ShardName> registeredShardNames() {
        return registeredShardNames(false);
    }

    /**
     * The names of the daemon's shards, and with {@code includeCompositeMembers} each composite's members after
     * it, under the names their progress is kept under. Each member has a progress row of its own, so a reader
     * of the progress rows asks for them; without them a member's row belongs to nothing registered.
     *
     * @throws IllegalStateException before {@link #assertValidity(Object)}
     */
    public List<ShardName> registeredShardNames(boolean includeCompositeMembers) {
        var names = new ArrayList<ShardName>();
        for (var shard : registeredAsyncShards().values()) {
            names.add(shard.name());
            if (includeCompositeMembers && shard.source() instanceof CompositeProjection composite) {
                names.addAll(composite.constituentShardNames(shard.name()));
            }
        }
        return names;
    }

    /**
     * The asynchronous shards of the projection class, or of the projections that write the document type.
     *
     * @throws IllegalStateException before {@link #assertValidity(Object)}
     */
    public List<ShardName> asyncShardNamesFor(Class<?> projectionOrPublishedType) {
        Objects.requireNonNull(projectionOrPublishedType, "projectionOrPublishedType");
        var names = new ArrayList<ShardName>();
        for (var shard : registeredAsyncShards().values()) {
            var source = shard.source();
            if (source == null) continue;
            if (source.implementationType() == projectionOrPublishedType
                || source instanceof PublishesTypes publisher && publisher.publishedTypes().contains(projectionOrPublishedType)) {
                names.add(shard.name());
            }
        }
        return names;
    }

    private Map<String, AsyncShard> registeredAsyncShards() {
        var shards = asyncShards;
        if (shards == null) {
            throw new IllegalStateException("The shards are known once assertValidity(options) has run, when the store is built");
        }
        return shards;
    }

    // ---- validity

    /**
     * Whether the store has the tag type registered. A projection that groups by a tag type nobody registered
     * builds from nothing, so {@link #assertValidity(Object)} refuses it. True unless overridden: tag types are
     * the store's, and the store that has them overrides this.
     */
    protected boolean isRegisteredTagType(Class<?> tagType) {
        return true;
    }

    /** One message for each tag type a projection groups by that {@link #isRegisteredTagType} does not know. */
    public List<String> findUnregisteredIdentityTagTypes() {
        var projections = new LinkedHashSet<TagGroupedProjection>();
        for (var source : all) {
            Object projection = source instanceof ProjectionWrapping wrapper ? wrapper.innerProjection() : source;
            if (projection instanceof TagGroupedProjection grouped) projections.add(grouped);
        }

        var messages = new ArrayList<String>();
        for (var projection : projections) {
            for (var tagType : projection.identityTagTypes()) {
                if (isRegisteredTagType(tagType)) continue;

                var name = projection instanceof ProjectionBase base ? base.name() : projection.getClass().getName();
                messages.add("Projection '" + name + "' groups by identityFromTag(" + tagType.getSimpleName() + ".class), but "
                    + tagType.getName() + " is not a registered tag type, so no event would ever carry a stored tag of it."
                    + " Register it when configuring the store.");
            }
        }
        return messages;
    }

    /**
     * Checks everything registered against the store's options, when the store is built, and fixes the daemon's
     * shards.
     *
     * @param options the store's options, handed to every projection that is a {@link ValidatedProjection} for
     *                their type
     * @throws DuplicateSubscriptionNamesException when two projections or subscriptions have one name
     * @throws InvalidProjectionException when a projection reports anything, with every message
     */
    public <T> void assertValidity(T options) {
        var sources = all;
        var subscribed = subscriptions;

        var byName = new LinkedHashMap<String, List<Object>>();
        for (var source : sources) byName.computeIfAbsent(source.name(), name -> new ArrayList<>()).add(source);
        for (var subscription : subscribed) byName.computeIfAbsent(subscription.name(), name -> new ArrayList<>()).add(subscription);

        var duplicates = new ArrayList<String>();
        for (var entry : byName.entrySet()) {
            if (entry.getValue().size() < 2) continue;
            var described = new ArrayList<String>();
            for (var source : entry.getValue()) described.add(source.toString());
            duplicates.add("Duplicate projection or subscription name '" + entry.getKey() + "': " + String.join(", ", described)
                + ". You can set the name of the projection or subscription to override the default names and thus avoid duplicates.");
        }
        if (!duplicates.isEmpty()) throw new DuplicateSubscriptionNamesException(String.join("; ", duplicates));

        // a source is not necessarily the projection the application wrote: a bare projection is registered
        // through a wrapper, so each is unwrapped first, and asked once however it is reached
        var asked = new ArrayList<Object>();
        var messages = new ArrayList<String>();
        for (var source : sources) {
            Object projection = source instanceof ProjectionWrapping wrapper ? wrapper.innerProjection() : source;
            if (!(projection instanceof ValidatedProjection<?> validated)) continue;
            if (options == null || !validated.optionsType().isInstance(options)) continue;
            if (containsSame(asked, projection)) continue;
            asked.add(projection);

            @SuppressWarnings("unchecked")
            var typed = (ValidatedProjection<T>) validated;
            messages.addAll(typed.validateConfiguration(options));
        }
        messages.addAll(findUnregisteredIdentityTagTypes());

        var shards = new LinkedHashMap<String, AsyncShard>();
        for (var source : sources) {
            if (source.lifecycle() != ProjectionLifecycle.ASYNC) continue;
            for (var shard : source.shards()) putShard(shards, shard);
        }
        for (var subscription : subscribed) {
            for (var shard : subscription.shards()) putShard(shards, shard);
        }
        asyncShards = shards;

        if (!messages.isEmpty()) throw new InvalidProjectionException(messages);
    }

    private static void putShard(Map<String, AsyncShard> shards, AsyncShard shard) {
        if (shards.putIfAbsent(shard.name().identity(), shard) != null) {
            throw new IllegalArgumentException("Two shards have the identity '" + shard.name().identity() + "'");
        }
    }

    private static boolean containsSame(List<Object> list, Object item) {
        for (var each : list) {
            if (each == item) return true;
        }
        return false;
    }
}
