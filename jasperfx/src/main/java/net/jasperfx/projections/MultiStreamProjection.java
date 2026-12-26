package net.jasperfx.projections;

import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import net.jasperfx.events.AggregateEventSlice;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.ShardRole;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.StrongTypedIds;
import net.jasperfx.events.daemon.ActionType;
import net.jasperfx.events.daemon.AggregationProjection;
import net.jasperfx.events.daemon.AggregationScope;
import net.jasperfx.events.daemon.ApplyEventException;
import net.jasperfx.events.daemon.ParkedIdentityText;
import net.jasperfx.events.grouping.AcrossTenantSlicer;
import net.jasperfx.events.grouping.AggregateGrouper;
import net.jasperfx.events.grouping.EventSlicer;
import net.jasperfx.events.grouping.FanoutMode;
import net.jasperfx.events.grouping.RuleBasedEventSlicer;
import net.jasperfx.events.grouping.SliceGroup;
import net.jasperfx.events.grouping.TenancyGrouping;
import net.jasperfx.events.grouping.TenantRollupSlicer;
import net.jasperfx.events.grouping.TenantedEventSlicer;

/**
 * A projection that builds one document from the events of many streams: grouping rules say which document each
 * event applies to, and an explicit {@code evolve} applies it. JasperFx's
 * {@code JasperFxMultiStreamProjectionBase} with the part of {@code JasperFxAggregationProjectionBase} it needs.
 *
 * <p><b>How it differs from .NET.</b>
 * <ul>
 *   <li>The events are applied by an override of exactly one of {@link #evolve}, {@link #evolveAsync},
 *       {@link #determineAction(Object, Object, List)} and
 *       {@link #determineAction(ProjectionSession, Object, Object, IdentitySetter, List)}. There are no
 *       {@code Apply} / {@code Create} / {@code ShouldDelete} methods found by convention, and no generated
 *       dispatcher to bind at startup.</li>
 *   <li>A rule names its event class as an argument where .NET takes a type argument:
 *       {@code identity(TripStarted.class, e -> e.day())}.</li>
 *   <li>The event types the projection reads are what it declares: {@link Handles} on the class,
 *       {@link #includeType}, {@link #deleteEvent}, {@link #transformsEvent} and the fan-out rules. A projection
 *       that declares none reads every event.</li>
 *   <li>The session is {@link ProjectionSession} and the write contract {@link StorageOperations}, where .NET
 *       has two type parameters.</li>
 *   <li>The version of the document is the store's to write: there is no {@code AggregateVersioning} here.</li>
 * </ul>
 *
 * @param <S>  the projected document
 * @param <ID> the document's identity
 */
public abstract class MultiStreamProjection<S, ID> extends ProjectionBase
    implements ProjectionSource, AggregateProjection, AggregationProjection<S, ID>, InlineProjection, HasIdentityAccess,
    TagGroupedProjection {

    private final Class<S> documentType;
    private final Class<ID> identityType;
    private final RuleBasedEventSlicer<S, ID> defaultSlicer;
    private final List<Class<?>> deleteEvents = new ArrayList<>();
    private final List<Class<?>> transformedEvents = new ArrayList<>();
    private final boolean overridesDetermineAction;
    private final boolean overridesDetermineActionWithSession;
    private final boolean overridesEvolve;
    private final boolean overridesEvolveAsync;
    private ProjectionExceptions projectionExceptions;
    private TenancyGrouping tenancyGrouping = TenancyGrouping.RESPECT_TENANT;
    private List<Class<?>> allEventTypes;

    /**
     * For a subclass that names its type arguments: {@code class DayProjection extends
     * MultiStreamProjection<Day, Integer>}. The classes are read from the declaration.
     *
     * @throws IllegalStateException when the subclass leaves a type argument open
     */
    @SuppressWarnings("unchecked")
    protected MultiStreamProjection() {
        this((Class<S>) typeArgument(null, 0), (Class<ID>) typeArgument(null, 1), null);
    }

    protected MultiStreamProjection(Class<S> documentType, Class<ID> identityType) {
        this(documentType, identityType, null);
    }

    @SuppressWarnings("unchecked")
    private MultiStreamProjection(Class<S> documentType, Class<ID> identityType, Void ignored) {
        this.documentType = documentType != null ? documentType : (Class<S>) typeArgument(getClass(), 0);
        this.identityType = identityType != null ? identityType : (Class<ID>) typeArgument(getClass(), 1);
        this.defaultSlicer = new RuleBasedEventSlicer<>(this.identityType);
        this.projectionExceptions = new ProjectionExceptions();
        name(this.documentType.getSimpleName());

        // the projection's document is what a rebuild clears first, and what a store reads as its state type
        options().deleteViewTypeOnTeardown(this.documentType);
        registerPublishedType(this.documentType);

        var declared = this.documentType.getAnnotation(ProjectionVersion.class);
        if (declared != null) version(declared.value());

        overridesDetermineAction = overrides("determineAction", Object.class, Object.class, List.class);
        overridesDetermineActionWithSession = overrides(
            "determineAction", ProjectionSession.class, Object.class, Object.class, IdentitySetter.class, List.class);
        overridesEvolve = overrides("evolve", Object.class, Object.class, EventEnvelope.class);
        overridesEvolveAsync = overrides("evolveAsync", Object.class, Object.class, ProjectionSession.class, EventEnvelope.class);
    }

    private static Class<?> typeArgument(Class<?> projectionType, int index) {
        if (projectionType == null) return null;
        for (Class<?> type = projectionType; type != null && type != Object.class; type = type.getSuperclass()) {
            if (type.getGenericSuperclass() instanceof ParameterizedType parameterized
                && parameterized.getRawType() == MultiStreamProjection.class) {
                var argument = parameterized.getActualTypeArguments()[index];
                if (argument instanceof Class<?> found) return found;
                if (argument instanceof ParameterizedType generic && generic.getRawType() instanceof Class<?> raw) return raw;
                break;
            }
        }
        throw new IllegalStateException(projectionType.getName()
            + " does not name the document and identity types of MultiStreamProjection in its declaration;"
            + " pass them to the constructor that takes the two classes");
    }

    private boolean overrides(String name, Class<?>... parameterTypes) {
        try {
            return getClass().getMethod(name, parameterTypes).getDeclaringClass() != MultiStreamProjection.class;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- what the projection is

    @Override
    public Class<S> aggregateType() { return documentType; }

    @Override
    public Class<ID> identityType() { return identityType; }

    @Override
    public AggregationScope scope() { return AggregationScope.MULTI_STREAM; }

    @Override
    public SubscriptionType type() { return SubscriptionType.MULTI_STREAM_PROJECTION; }

    /** The one shard of the projection. */
    @Override
    public List<ShardName> shardNames() {
        return List.of(ShardName.compose(name(), version()));
    }

    @Override
    public Class<?> implementationType() { return getClass(); }

    @Override
    public List<AsyncShard> shards() {
        return List.of(new AsyncShard(options(), ShardRole.PROJECTION, ShardName.compose(name(), version()), this, this));
    }

    /** The projection itself: its inline pass is {@link #apply(StorageOperations, List)}. */
    @Override
    public InlineProjection buildForInline() { return this; }

    /** A projection that rolls every tenant up cannot be replayed as a member of a composite. */
    @Override
    public boolean canParticipateInCompositeReplay() {
        return tenancyGrouping != TenancyGrouping.ROLL_UP_BY_TENANT;
    }

    /** How the tenants of the events are treated. {@link TenancyGrouping#RESPECT_TENANT} unless set. */
    public TenancyGrouping tenancyGrouping() { return tenancyGrouping; }

    public void tenancyGrouping(TenancyGrouping tenancyGrouping) {
        this.tenancyGrouping = Objects.requireNonNull(tenancyGrouping, "tenancyGrouping");
    }

    /**
     * Makes one document per tenant, with the tenant id as its identity.
     *
     * @throws IllegalStateException when the identity is neither a {@code String} nor a wrapper of one
     */
    public void rollUpByTenant() {
        if (StrongTypedIds.simpleTypeOf(identityType) != String.class) {
            throw new IllegalStateException(
                "Rolling up by Tenant Id requires the identity type to be string or a value type whose 'simple' type is string");
        }
        tenancyGrouping = TenancyGrouping.ROLL_UP_BY_TENANT;
    }

    /** Reads only the events of streams whose aggregate type is the document type. */
    public void filterIncomingEventsOnStreamType() {
        filterIncomingEventsOnStreamType(documentType);
    }

    /**
     * The classifier of the failures an applied event raises: one of the projection's own until a store hands
     * it the store's.
     */
    public ProjectionExceptions projectionExceptions() { return projectionExceptions; }

    public void projectionExceptions(ProjectionExceptions projectionExceptions) {
        this.projectionExceptions = Objects.requireNonNull(projectionExceptions, "projectionExceptions");
    }

    // ---- grouping rules

    /** An event whose data is of the type applies to the document its data names. */
    public <E> void identity(Class<E> eventType, Function<? super E, ? extends ID> identity) {
        defaultSlicer.identity(eventType, identity);
    }

    /** An event whose data is of the type applies to the document the event names, its metadata included. */
    public <E> void identityFromEvent(Class<E> eventType, Function<? super EventEnvelope<E>, ? extends ID> identity) {
        defaultSlicer.identityFromEvent(eventType, identity);
    }

    /** An event whose data is of the type applies to each document its data names. */
    public <E> void identities(Class<E> eventType, Function<? super E, ? extends Iterable<? extends ID>> identities) {
        defaultSlicer.identities(eventType, identities);
    }

    /** An event whose data is of the type applies to each document the event names. */
    public <E> void identitiesFromEvent(
        Class<E> eventType, Function<? super EventEnvelope<E>, ? extends Iterable<? extends ID>> identities) {
        defaultSlicer.identitiesFromEvent(eventType, identities);
    }

    /**
     * An event whose data is of the type applies to the document its stream names. A rule the daemon can
     * invert: an identity's events are found again by reading its stream.
     */
    public void identityFromStream(Class<?> eventType) {
        defaultSlicer.identityFromStream(eventType);
    }

    /**
     * An event applies to the document of each stored tag of the type it carries. A rule the daemon can
     * invert. The projection's events are loaded with their tags.
     */
    public void identityFromTag(Class<?> tagType) {
        defaultSlicer.identityFromTag(tagType);
        includeEventTags(true);
    }

    /** A grouping rule of the application's own, which may read documents through the session. */
    public void customGrouping(AggregateGrouper<ID> grouper) {
        defaultSlicer.customGrouping(grouper);
    }

    /** Turns each event of the type into itself followed by one event per child, within each slice. */
    public <E, CHILD> void fanOut(Class<E> eventType, Function<? super E, ? extends Iterable<? extends CHILD>> fanOut) {
        fanOut(eventType, fanOut, FanoutMode.AFTER_GROUPING);
    }

    public <E, CHILD> void fanOut(Class<E> eventType, Function<? super E, ? extends Iterable<? extends CHILD>> fanOut, FanoutMode mode) {
        includeType(eventType);
        defaultSlicer.fanOut(eventType, fanOut, mode);
    }

    /** The same, with the function handed the event and not only its data. */
    public <E, CHILD> void fanOutEvent(Class<E> eventType, Function<? super EventEnvelope<E>, ? extends Iterable<? extends CHILD>> fanOut) {
        fanOutEvent(eventType, fanOut, FanoutMode.AFTER_GROUPING);
    }

    public <E, CHILD> void fanOutEvent(
        Class<E> eventType, Function<? super EventEnvelope<E>, ? extends Iterable<? extends CHILD>> fanOut, FanoutMode mode) {
        includeType(eventType);
        defaultSlicer.fanOutEvent(eventType, fanOut, mode);
    }

    /** An event of the type deletes the document. */
    public void deleteEvent(Class<?> eventType) {
        deleteEvents.add(eventType);
    }

    /** An event of the type is read although {@code evolve} is not the one that names it. */
    public void transformsEvent(Class<?> eventType) {
        transformedEvents.add(eventType);
    }

    @Override
    public List<Class<?>> identityTagTypes() { return defaultSlicer.rules().tagTypes(); }

    // ---- applying events

    /**
     * Applies one event. Override this, or one of {@link #evolveAsync} and the two {@code determineAction}.
     *
     * @param snapshot the document before the event; null when there is none
     * @return the document after the event; null deletes it
     */
    public S evolve(S snapshot, ID id, EventEnvelope<?> event) {
        throw new UnsupportedOperationException(getClass().getName() + " does not override evolve");
    }

    /**
     * Applies one event with a session to read other documents through. Unless overridden, it is
     * {@link #evolve}.
     */
    public CompletionStage<S> evolveAsync(S snapshot, ID id, ProjectionSession session, EventEnvelope<?> event) {
        return CompletableFuture.completedFuture(evolve(snapshot, id, event));
    }

    /**
     * Applies all the events of a slice and says what to do with the result. Override it for a projection that
     * decides more than store or delete, such as a soft delete.
     */
    public SnapshotAction<S> determineAction(S snapshot, ID identity, List<EventEnvelope<?>> events) {
        throw new UnsupportedOperationException(getClass().getName() + " does not override determineAction");
    }

    /**
     * The same with the session and the identity setter. Unless overridden: the override of the simpler
     * {@code determineAction} when there is one; else a delete when an event is of a delete type and the
     * document exists, and otherwise the events applied one by one through {@code evolve}, storing the result
     * or deleting a document that the events ended.
     */
    @Override
    public SnapshotAction<S> determineAction(
        ProjectionSession session, S snapshot, ID identity, IdentitySetter<S, ID> identitySetter, List<EventEnvelope<?>> events) {
        if (overridesDetermineAction) return determineAction(snapshot, identity, events);

        // does the document exist before the events are applied?
        var exists = snapshot != null;
        if (matchesAnyDeleteType(events)) {
            return exists ? SnapshotAction.delete(snapshot) : SnapshotAction.nothing(snapshot);
        }

        for (var event : events) {
            try {
                snapshot = overridesEvolveAsync
                    ? join(evolveAsync(snapshot, identity, session, event))
                    : evolve(snapshot, identity, event);
            } catch (RuntimeException e) {
                // a transient failure goes up as it is, for the retries
                if (projectionExceptions.isExceptionTransient(e)) throw e;
                throw new ApplyEventException(event, e, documentType);
            }
        }

        if (snapshot == null) return exists ? SnapshotAction.delete(null) : SnapshotAction.nothing(null);
        return SnapshotAction.store(snapshot);
    }

    private static <T> T join(CompletionStage<T> stage) {
        try {
            return stage.toCompletableFuture().join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw e;
        }
    }

    @Override
    public boolean matchesAnyDeleteType(List<? extends EventEnvelope<?>> events) {
        if (deleteEvents.isEmpty()) return false;
        for (var event : events) {
            if (deleteEvents.contains(event.eventType())) return true;
        }
        return false;
    }

    /** Copies metadata of an applied event onto the document. Returns the snapshot as it is unless overridden. */
    @Override
    public S applyMetadata(S snapshot, EventEnvelope<?> event) {
        return snapshot;
    }

    @Override
    public S tryApplyMetadata(List<? extends EventEnvelope<?>> events, S aggregate, ID id, IdentitySetter<S, ID> identitySetter) {
        if (aggregate == null) return null;
        for (var event : events) aggregate = applyMetadata(aggregate, event);
        identitySetter.setIdentity(aggregate, id);
        return aggregate;
    }

    /** Raises events and publishes messages for a slice that was applied. Nothing unless overridden. */
    @Override
    public void raiseSideEffects(StorageOperations operations, AggregateEventSlice<S> slice) {
    }

    /** Reads what a tenant's slices refer to, before they are applied. Nothing unless overridden. */
    @Override
    public void enrichEvents(SliceGroup<S, ID> group, ProjectionSession session) {
    }

    // ---- validity and the event filter

    /**
     * Checks the projection and fills its event filter. Called when the projection is registered.
     *
     * @throws InvalidProjectionException when the projection overrides none or more than one of the methods
     *                                    that apply events, or has no grouping rule
     */
    @Override
    public final void assembleAndAssertValidity() {
        super.assembleAndAssertValidity();

        var overridden = new ArrayList<String>();
        if (overridesDetermineAction) overridden.add("determineAction");
        if (overridesDetermineActionWithSession) overridden.add("determineAction(session)");
        if (overridesEvolve) overridden.add("evolve");
        if (overridesEvolveAsync) overridden.add("evolveAsync");

        if (overridden.isEmpty()) {
            throw new InvalidProjectionException(getClass().getName()
                + " applies no events: override one of evolve, evolveAsync or determineAction");
        }
        if (overridden.size() > 1) {
            throw new InvalidProjectionException(
                "Only one of these methods can be overridden: " + String.join(", ", overridden));
        }

        for (var type : determineEventTypes()) {
            if (!includedEventTypes().contains(type)) includeType(type);
        }
        allEventTypes = null;

        if (tenancyGrouping == TenancyGrouping.ROLL_UP_BY_TENANT) return;

        if (!defaultSlicer.hasAnyRules()) {
            throw new InvalidProjectionException(
                getClass().getName() + " is a multi-stream projection, but has no defined event slicing rules.");
        }
    }

    private List<Class<?>> determineEventTypes() {
        var types = new LinkedHashSet<Class<?>>(HandledEvents.of(getClass()));
        types.addAll(deleteEvents);
        types.addAll(transformedEvents);
        types.addAll(includedEventTypes());
        return List.copyOf(types);
    }

    /** The event types the projection reads; empty when it reads every event. */
    @Override
    public List<Class<?>> allEventTypes() {
        if (allEventTypes == null) allEventTypes = determineEventTypes();
        return allEventTypes;
    }

    /** Whether any of the event types is one the projection reads. */
    public boolean appliesTo(Iterable<Class<?>> eventTypes) {
        var all = allEventTypes();
        // with no declared types, any event may apply
        if (all.isEmpty()) return true;

        for (var type : eventTypes) {
            for (var mine : all) {
                if (mine.isAssignableFrom(type)) return true;
            }
        }
        return false;
    }

    // ---- slicing

    @Override
    public EventSlicer buildSlicer(ProjectionSession session) {
        return switch (tenancyGrouping) {
            case RESPECT_TENANT -> new TenantedEventSlicer<>(session, defaultSlicer);
            case ACROSS_TENANTS -> new AcrossTenantSlicer<>(session, defaultSlicer);
            case ROLL_UP_BY_TENANT -> {
                if (StrongTypedIds.simpleTypeOf(identityType) != String.class) {
                    throw new IllegalStateException(
                        "The tenant id rollup requires either an identifier of type string or a strong typed identifier that wraps a string");
                }
                yield new TenantRollupSlicer<S, ID>(identityType);
            }
        };
    }

    // ---- inline

    /**
     * Applies the events of a save to the documents they belong to, in the save: slices the events, loads each
     * tenant's documents in one read, applies each slice and hands the result to the storage.
     *
     * @throws IllegalStateException when a side effect raises an event, which an inline projection cannot append
     */
    @Override
    public void apply(StorageOperations operations, List<StreamAction> streams) {
        var events = new ArrayList<EventEnvelope<?>>();
        for (var stream : streams) events.addAll(stream.events());
        EventSlice.markInlineOrder(events);

        for (var raw : buildSlicer(operations).slice(events)) {
            if (!(raw instanceof SliceGroup<?, ?>)) continue;
            @SuppressWarnings("unchecked") var group = (SliceGroup<S, ID>) raw;

            var storage = operations.<S, ID>fetchProjectionStorage(documentType, group.tenantId());
            var ids = new ArrayList<ID>();
            for (var slice : group.slices()) ids.add(slice.id());
            var snapshots = storage.loadMany(ids);

            for (var slice : group.slices()) {
                var decided = determineAction(operations, snapshots.get(slice.id()), slice.id(), storage, slice.events());
                var finalSnapshot = tryApplyMetadata(slice.events(), decided.snapshot(), slice.id(), storage);

                storage.applyInline(finalSnapshot, decided.action(), slice.id(), group.tenantId());
                slice.snapshot(finalSnapshot);

                if (!operations.enableSideEffectsOnInlineProjections()) continue;

                raiseSideEffects(operations, slice.id(), slice);

                if (slice.hasRaisedEvents()) {
                    throw new IllegalStateException("Events cannot be appended in projection side effects from Inline projections");
                }
                if (slice.hasPublishedMessages()) slice.publishMessages(operations.messageSink());
                if (slice.hasPublishedMessagesWithMetadata()) {
                    var sink = operations.messageSink();
                    for (var published : slice.publishedMessagesWithMetadata()) sink.publish(published.getKey(), published.getValue());
                }
            }
        }
    }

    // ---- one identity

    /**
     * How the events of one identity are found: by stream or tag when every grouping rule is declared so, by the
     * slice index when it is on, and otherwise only by scanning.
     */
    @Override
    public IdentityAccess identityAccess() {
        if (tenancyGrouping == TenancyGrouping.ROLL_UP_BY_TENANT) {
            return IdentityAccess.scanOnly(
                "rollUpByTenant() makes the tenant the identity, and a tenant's events can only be found by scanning them.");
        }

        var sliceIndex = options().sliceIndex();
        if (sliceIndex != null) {
            if (defaultSlicer.hasLookupGrouping() && defaultSlicer.hasBeforeGroupingFanOut()) {
                return IdentityAccess.scanOnly(
                    "A custom grouping combined with a fan-out before grouping can't be replayed from the slice index: the index"
                        + " records the parent event, and only the custom grouping knows which of its children went where.");
            }

            var grouping = !defaultSlicer.hasLookupGrouping()
                ? "replays slice its indexed events again"
                : sliceIndex.customGroupingReplay() == SliceIndexGroupingReplay.AS_RECORDED
                    ? "replays give an identity the events the index recorded for it, without running the custom grouping again"
                    : "replays run the custom grouping again over the indexed events (rerunCustomGroupingOnReplay())";

            return IdentityAccess.sliceIndex("The slice index (useSliceIndex(), retention " + sliceIndex.retention()
                + ") records which identities each event went to; " + grouping + ".");
        }

        if (tenancyGrouping == TenancyGrouping.ACROSS_TENANTS) {
            return IdentityAccess.scanOnly(
                "Grouping across tenants puts every tenant's events in one identity, so its events can't be read by stream or tag."
                    + " Turn on the slice index with useSliceIndex().");
        }

        return defaultSlicer.identityAccess();
    }

    /** Which sources a store reads for one identity's events. */
    public IdentitySourcePlan identitySources() {
        var access = identityAccess();
        var acrossTenants = tenancyGrouping == TenancyGrouping.ACROSS_TENANTS;

        return switch (access.accessClass()) {
            case SLICE_INDEX -> {
                var asRecorded = defaultSlicer.hasLookupGrouping()
                    && options().sliceIndex().customGroupingReplay() == SliceIndexGroupingReplay.AS_RECORDED;
                yield new IdentitySourcePlan(access, false, List.of(), true, asRecorded, acrossTenants);
            }
            case STREAM, TAG -> new IdentitySourcePlan(
                access, defaultSlicer.rules().hasStreamRules(), defaultSlicer.rules().tagTypes(), false, false, false);
            default -> new IdentitySourcePlan(access, false, List.of(), false, false, acrossTenants);
        };
    }

    /**
     * The slice of one identity out of the events a store read for it: the events as they are when the slice
     * index recorded them for the identity, and otherwise what the grouping rules give the identity.
     *
     * @return the slice, or null when none of the events is the identity's
     */
    public EventSlice<S, ID> sliceForIdentity(
        ProjectionSession session, String tenantId, ID id, List<EventEnvelope<?>> candidates, boolean asRecorded) {
        if (asRecorded) {
            var recorded = new EventSlice<S, ID>(id, tenantId, candidates);
            defaultSlicer.applyAfterGroupingFanOut(recorded);
            return recorded;
        }

        var groupTenant = tenancyGrouping == TenancyGrouping.ACROSS_TENANTS ? StorageConstants.DEFAULT_TENANT_ID : tenantId;
        for (var raw : buildSlicer(session).slice(candidates)) {
            if (!(raw instanceof SliceGroup<?, ?>)) continue;
            @SuppressWarnings("unchecked") var group = (SliceGroup<S, ID>) raw;
            if (Objects.equals(group.tenantId(), groupTenant)) {
                var slice = group.findSlice(id);
                if (slice != null) return slice;
            }
        }
        return null;
    }

    /**
     * The identity of this projection that a value names: the value itself, or the identity its stored text
     * reads as.
     *
     * @throws IllegalArgumentException for a value of another type
     */
    public ID coerceIdentity(Object identity) {
        Objects.requireNonNull(identity, "identity");
        if (identityType.isInstance(identity)) return identityType.cast(identity);
        if (identity instanceof String text) return ParkedIdentityText.parse(text, identityType);
        throw new IllegalArgumentException("Projection '" + name() + "' is keyed by " + identityType.getName() + ", not "
            + identity.getClass().getName() + ".");
    }

    /**
     * Builds one identity's document again from its events: removes the stored document, applies the events in
     * sequence order from nothing and writes the result.
     *
     * @return what was done; {@link ActionType#NOTHING} when there are no events
     */
    public ActionType refoldIdentity(StorageOperations operations, String tenantId, ID id, List<? extends EventEnvelope<?>> events) {
        Objects.requireNonNull(operations, "operations");
        Objects.requireNonNull(events, "events");

        var storage = operations.<S, ID>fetchProjectionStorage(documentType, tenantId);
        storage.hardDeleteById(id);
        if (events.isEmpty()) return ActionType.NOTHING;

        var ordered = new ArrayList<EventEnvelope<?>>(events);
        ordered.sort(Comparator.comparingLong(EventEnvelope::sequence));

        var decided = determineAction(operations, null, id, storage, ordered);
        var action = decided.action();
        if (action == ActionType.NOTHING || action == ActionType.HARD_DELETE) return action;

        var snapshot = decided.snapshot();
        if (action != ActionType.DELETE) snapshot = tryApplyMetadata(ordered, snapshot, id, storage);

        storage.applyInline(snapshot, action, id, tenantId);
        return action;
    }
}
