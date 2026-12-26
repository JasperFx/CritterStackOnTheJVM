package net.jasperfx.events.grouping;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.projections.AggregateCache;
import net.jasperfx.projections.AggregateCacheSource;
import net.jasperfx.projections.DictionaryAggregateCache;
import net.jasperfx.projections.NulloAggregateCache;

/**
 * The slices of one tenant: the events of a page, grouped by the identity of the projected document each applies
 * to. A slicer fills it, a projection's enrichment reads other documents into it, and the runner applies each
 * slice. JasperFx's {@code SliceGroup<TDoc, TId>}.
 *
 * <p>Type arguments are erased on the JVM, so the calls that .NET steers by a type argument take the class:
 * {@code enrichWith(User.class).forEvent(Assigned.class)}. The enrichment calls block where .NET's are tasks.
 * Not here: {@code UsingStore<TStore>()}, which resolves another store from .NET's service provider; use
 * {@link EntityStep#withAlternateSession}.
 *
 * @param <S>  the projected document
 * @param <ID> the document's identity
 */
public class SliceGroup<S, ID> implements EventGrouping<ID> {
    private final Map<ID, EventSlice<S, ID>> slices = new LinkedHashMap<>();
    private final String tenantId;
    private List<AggregateCacheSource> upstream = new ArrayList<>();
    private StorageOperations operations;

    public SliceGroup(String tenantId) {
        this.tenantId = tenantId;
    }

    /** A group of the default tenant. */
    public SliceGroup() {
        this(StorageConstants.DEFAULT_TENANT_ID);
    }

    public String tenantId() { return tenantId; }

    /** The slices, in the order their identities were first seen. */
    public Collection<EventSlice<S, ID>> slices() { return Collections.unmodifiableCollection(slices.values()); }

    /** The slice of an identity, made when there is none yet. */
    public EventSlice<S, ID> slice(ID id) {
        return slices.computeIfAbsent(id, key -> new EventSlice<>(key, tenantId));
    }

    /** The slice of an identity, or null. */
    public EventSlice<S, ID> findSlice(ID id) { return slices.get(id); }

    /** Puts a slice made elsewhere under its identity, in place of any the group had. */
    public void putSlice(EventSlice<S, ID> slice) {
        slices.put(slice.id(), slice);
    }

    // ---- grouping

    @Override
    public void addEvent(ID id, EventEnvelope<?> event) {
        if (!isEmpty(id)) slice(id).addEvent(event);
    }

    @Override
    public void addEvents(ID id, Iterable<? extends EventEnvelope<?>> events) {
        if (!isEmpty(id)) slice(id).addEvents(events);
    }

    @Override
    public <E> void addEvents(Class<E> eventType, Function<? super E, ? extends ID> singleIdSource, Iterable<? extends EventEnvelope<?>> events) {
        for (var event : events) {
            if (eventType.isInstance(event.data())) addEvent(singleIdSource.apply(eventType.cast(event.data())), event);
        }
    }

    @Override
    public <E> void addEventsToMany(
        Class<E> eventType, Function<? super E, ? extends Iterable<? extends ID>> multipleIdSource,
        Iterable<? extends EventEnvelope<?>> events) {
        for (var event : events) {
            if (!eventType.isInstance(event.data())) continue;
            for (var id : multipleIdSource.apply(eventType.cast(event.data()))) addEvent(id, event);
        }
    }

    @Override
    public <E> void addEventsByEnvelope(
        Class<E> eventType, Function<? super EventEnvelope<E>, ? extends ID> singleIdSource,
        Iterable<? extends EventEnvelope<?>> events) {
        for (var event : events) {
            if (eventType.isInstance(event.data())) addEvent(singleIdSource.apply(typed(event)), event);
        }
    }

    @Override
    public void addEventsByEnvelope(Function<? super EventEnvelope<?>, ? extends ID> singleIdSource, Iterable<? extends EventEnvelope<?>> events) {
        for (var event : events) addEvent(singleIdSource.apply(event), event);
    }

    @Override
    public <E> void addEventsToManyByEnvelope(
        Class<E> eventType, Function<? super EventEnvelope<E>, ? extends Iterable<? extends ID>> multipleIdSource,
        Iterable<? extends EventEnvelope<?>> events) {
        for (var event : events) {
            if (!eventType.isInstance(event.data())) continue;
            for (var id : multipleIdSource.apply(typed(event))) addEvent(id, event);
        }
    }

    @Override
    public <SRC, CHILD> void fanOutOnEach(Class<SRC> sourceType, Function<? super SRC, ? extends Iterable<? extends CHILD>> fanOut) {
        for (var slice : slices.values()) slice.fanOut(sourceType, fanOut);
    }

    public void applyFanOutRules(List<? extends FanOutRule> rules) {
        for (var slice : slices.values()) slice.applyFanOutRules(rules);
    }

    /**
     * Whether an identity is the empty value, under which no event is put: null, and what .NET calls the default
     * of a value type, the all-zero {@code UUID} and a zero number.
     */
    static boolean isEmpty(Object id) {
        if (id == null) return true;
        if (id instanceof UUID uuid) return uuid.getMostSignificantBits() == 0 && uuid.getLeastSignificantBits() == 0;
        if (id instanceof Integer number) return number == 0;
        if (id instanceof Long number) return number == 0;
        return false;
    }

    @SuppressWarnings("unchecked")
    private static <E> EventEnvelope<E> typed(EventEnvelope<?> event) {
        return (EventEnvelope<E>) event;
    }

    // ---- what the runner hands the group

    /**
     * The earlier stages of a composite projection, whose caches an enrichment reads before it loads. Set by
     * the slicer from the range it slices.
     */
    public List<AggregateCacheSource> upstream() { return upstream; }

    public void upstream(List<AggregateCacheSource> upstream) {
        this.upstream = Objects.requireNonNull(upstream, "upstream");
    }

    /** The session the enrichment loads with; null outside a projection's execution. */
    public StorageOperations operations() { return operations; }

    public void operations(StorageOperations operations) {
        this.operations = operations;
    }

    /**
     * The cache of an entity type that an earlier stage holds for this group's tenant, or null. JasperFx's
     * {@code TryFindUpstreamCache}.
     */
    public <EID, ENTITY> AggregateCache<EID, ENTITY> findUpstreamCache(Class<ENTITY> entityType) {
        for (var source : upstream) {
            var caching = source.<EID, ENTITY>findAggregateCache(entityType);
            if (caching != null) return caching.cacheFor(tenantId);
        }
        return null;
    }

    // ---- enrichment

    /**
     * Starts an enrichment: loading the entities of a type that the slices' events name, in one read for the
     * whole group, and handing each to the slice that names it.
     *
     * @throws IllegalStateException outside a projection's execution
     */
    public <ENTITY> EntityStep<ENTITY> enrichWith(Class<ENTITY> entityType) {
        return new EntityStep<>(entityType, requireOperations(), false);
    }

    /**
     * Adds to every slice a reference to the document of another projection that has the slice's own identity.
     *
     * @throws IllegalStateException outside a projection's execution
     */
    public <T> void referencePeerView(Class<T> viewType) {
        var session = requireOperations();
        var ids = new ArrayList<ID>(slices.keySet());
        var cache = this.<ID, T>fetch(viewType, session, ids, false);
        for (var slice : slices.values()) {
            var item = cache.find(slice.id());
            if (item != null) slice.reference(item);
        }
    }

    private StorageOperations requireOperations() {
        if (operations == null) {
            throw new IllegalStateException("This method can only be used within projection execution");
        }
        return operations;
    }

    private <EID, ENTITY> AggregateCache<EID, ENTITY> fetch(
        Class<ENTITY> entityType, StorageOperations session, List<EID> ids, boolean closeAfterUse) {
        try {
            var cache = this.<EID, ENTITY>findUpstreamCache(entityType);
            var storage = session.<ENTITY, EID>fetchProjectionStorage(entityType, tenantId);

            if (ids.isEmpty()) return new NulloAggregateCache<>();

            if (cache == null) return new DictionaryAggregateCache<>(storage.loadMany(ids));

            var toLoad = new ArrayList<EID>();
            for (var id : ids) {
                if (!cache.contains(id)) toLoad.add(id);
            }
            if (toLoad.isEmpty()) return cache;

            storage.loadMany(toLoad).forEach(cache::store);
            return cache;
        } finally {
            if (closeAfterUse) session.close();
        }
    }

    /** What an enrichment does with an entity it found for an event of a slice. */
    @FunctionalInterface
    public interface Enrichment<S, ID, EVENT, ENTITY> {
        void apply(EventSlice<S, ID> slice, EVENT event, ENTITY entity);
    }

    /** An enrichment that reads the entities itself, handed the slices, the matching events and any cache. */
    @FunctionalInterface
    public interface EntityQueryEnrichment<S, ID, E, EID, ENTITY> {
        void apply(List<EventSlice<S, ID>> slices, List<EventEnvelope<E>> events, AggregateCache<EID, ENTITY> cache);
    }

    /** The entity type is chosen; next, the events that name the entity. */
    public final class EntityStep<ENTITY> {
        private final Class<ENTITY> entityType;
        private final StorageOperations session;
        private final boolean closeAfterUse;

        private EntityStep(Class<ENTITY> entityType, StorageOperations session, boolean closeAfterUse) {
            this.entityType = Objects.requireNonNull(entityType, "entityType");
            this.session = session;
            this.closeAfterUse = closeAfterUse;
        }

        /** For the events whose data is of one type. */
        public <E> EventStep<ENTITY, E> forEvent(Class<E> eventType) {
            return new EventStep<>(entityType, Objects.requireNonNull(eventType, "eventType"), session, closeAfterUse);
        }

        /** For the events whose data is of any of several types. */
        public EventsStep<ENTITY> forEvents(Class<?>... eventTypes) {
            return new EventsStep<>(entityType, session, closeAfterUse, eventTypes);
        }

        /**
         * Loads through another session, of another store or database, which is closed after the load.
         */
        public EntityStep<ENTITY> withAlternateSession(StorageOperations alternateSession) {
            return new EntityStep<>(entityType, alternateSession, true);
        }
    }

    /** The events are of several types; next, where the entity's identity comes from. */
    public final class EventsStep<ENTITY> {
        private final Class<ENTITY> entityType;
        private final StorageOperations session;
        private final boolean closeAfterUse;
        private final List<Class<?>> eventTypes;

        private EventsStep(Class<ENTITY> entityType, StorageOperations session, boolean closeAfterUse, Class<?>[] eventTypes) {
            Objects.requireNonNull(eventTypes, "eventTypes");
            if (eventTypes.length == 0) throw new IllegalArgumentException("At least one event type is required");
            for (var type : eventTypes) {
                if (type == null) throw new IllegalArgumentException("Event types cannot contain null values");
            }
            this.entityType = entityType;
            this.session = session;
            this.closeAfterUse = closeAfterUse;
            this.eventTypes = List.copyOf(new LinkedHashSet<>(List.of(eventTypes)));
        }

        public <EID> IdentityStep<ENTITY, EventEnvelope<?>, EID> forEntityId(Function<? super EventEnvelope<?>, ? extends EID> identitySource) {
            Objects.requireNonNull(identitySource, "identitySource");
            return new IdentityStep<>(entityType, session, this::matches, (slice, event) -> Collections.singletonList(identitySource.apply(event)), false, closeAfterUse);
        }

        /** The same as {@link #forEntityId}: with several event types the function is always handed the event. */
        public <EID> IdentityStep<ENTITY, EventEnvelope<?>, EID> forEntityIdFromEvent(Function<? super EventEnvelope<?>, ? extends EID> identitySource) {
            return forEntityId(identitySource);
        }

        /** The entity has the slice's own identity. */
        public IdentityStep<ENTITY, EventEnvelope<?>, ID> forEntityIdFromStreamId() {
            return new IdentityStep<>(entityType, session, this::matches, (slice, event) -> List.of(slice.id()), false, closeAfterUse);
        }

        private EventEnvelope<?> matches(EventEnvelope<?> event) {
            for (var type : eventTypes) {
                if (type.isInstance(event.data())) return event;
            }
            return null;
        }
    }

    /** The events are of one type; next, where the entity's identity comes from. */
    public final class EventStep<ENTITY, E> {
        private final Class<ENTITY> entityType;
        private final Class<E> eventType;
        private final StorageOperations session;
        private final boolean closeAfterUse;

        private EventStep(Class<ENTITY> entityType, Class<E> eventType, StorageOperations session, boolean closeAfterUse) {
            this.entityType = entityType;
            this.eventType = eventType;
            this.session = session;
            this.closeAfterUse = closeAfterUse;
        }

        /** The identity is in the event's data. */
        public <EID> IdentityStep<ENTITY, EventEnvelope<E>, EID> forEntityId(Function<? super E, ? extends EID> identitySource) {
            return step((slice, event) -> Collections.singletonList(identitySource.apply(event.data())), false);
        }

        /** The identity is read from the event, its metadata included. */
        public <EID> IdentityStep<ENTITY, EventEnvelope<E>, EID> forEntityIdFromEvent(Function<? super EventEnvelope<E>, ? extends EID> identitySource) {
            return step((slice, event) -> Collections.singletonList(identitySource.apply(event)), false);
        }

        /** The event's data names several entities. */
        public <EID> IdentityStep<ENTITY, EventEnvelope<E>, EID> forEntityIds(Function<? super E, ? extends Iterable<? extends EID>> identitiesSource) {
            return step((slice, event) -> identitiesSource.apply(event.data()), true);
        }

        /** The event names several entities, its metadata included. */
        public <EID> IdentityStep<ENTITY, EventEnvelope<E>, EID> forEntityIdsFromEvent(
            Function<? super EventEnvelope<E>, ? extends Iterable<? extends EID>> identitiesSource) {
            return step((slice, event) -> identitiesSource.apply(event), true);
        }

        /** The entity has the slice's own identity. */
        public IdentityStep<ENTITY, EventEnvelope<E>, ID> forEntityIdFromStreamId() {
            return step((slice, event) -> List.of(slice.id()), false);
        }

        /**
         * Hands the slices and their matching events to an enrichment that reads the entities itself. Nothing is
         * called when no slice has a matching event.
         */
        public <EID> void enrichUsingEntityQuery(EntityQueryEnrichment<S, ID, E, EID, ENTITY> enrichment) {
            var all = new ArrayList<>(slices.values());
            var events = new ArrayList<EventEnvelope<E>>();
            for (var slice : all) {
                for (var event : slice.events()) {
                    var match = matches(event);
                    if (match != null) events.add(match);
                }
            }
            if (events.isEmpty()) return;

            enrichment.apply(all, events, SliceGroup.this.<EID, ENTITY>findUpstreamCache(entityType));
        }

        private <EID> IdentityStep<ENTITY, EventEnvelope<E>, EID> step(
            BiFunction<EventSlice<S, ID>, EventEnvelope<E>, ? extends Iterable<? extends EID>> identities, boolean distinct) {
            return new IdentityStep<>(entityType, session, this::matches, identities, distinct, closeAfterUse);
        }

        private EventEnvelope<E> matches(EventEnvelope<?> event) {
            return eventType.isInstance(event.data()) ? typed(event) : null;
        }
    }

    /**
     * The identities are known; last, what to do with each entity found. JasperFx's {@code IdentityStep},
     * {@code MultiIdentityStep} and {@code MultiEventIdentityStep}, which differ only in the event handed over.
     *
     * @param <EVENT> what the enrichment is handed: {@code EventEnvelope<E>} for one event type, any event for
     *                several
     */
    public final class IdentityStep<ENTITY, EVENT extends EventEnvelope<?>, EID> {
        private final Class<ENTITY> entityType;
        private final StorageOperations session;
        private final Function<EventEnvelope<?>, EVENT> matcher;
        private final BiFunction<EventSlice<S, ID>, EVENT, ? extends Iterable<? extends EID>> identities;
        private final boolean distinct;
        private final boolean closeAfterUse;

        private IdentityStep(
            Class<ENTITY> entityType, StorageOperations session, Function<EventEnvelope<?>, EVENT> matcher,
            BiFunction<EventSlice<S, ID>, EVENT, ? extends Iterable<? extends EID>> identities, boolean distinct,
            boolean closeAfterUse) {
            this.entityType = entityType;
            this.session = session;
            this.matcher = matcher;
            this.identities = identities;
            this.distinct = distinct;
            this.closeAfterUse = closeAfterUse;
        }

        /** Loads the entities and hands each to the enrichment, with the slice and the event that names it. */
        public void enrich(Enrichment<S, ID, EVENT, ENTITY> application) {
            var cache = fetchEntities();
            for (var slice : slices.values()) {
                // a copy: the enrichment may replace events of the slice or add to them
                for (var event : new ArrayList<>(slice.events())) {
                    var match = matcher.apply(event);
                    if (match == null) continue;

                    for (var id : identities.apply(slice, match)) {
                        var entity = cache.find(id);
                        if (entity != null) application.apply(slice, match, entity);
                    }
                }
            }
        }

        /** Adds each entity found to its slice as a reference. */
        public void addReferences() {
            enrich((slice, event, entity) -> slice.reference(entity));
        }

        /**
         * The entities the slices' events name: from an earlier stage's cache where there is one, loading only
         * what the cache lacks, else loaded in one read.
         */
        public AggregateCache<EID, ENTITY> fetchEntities() {
            Collection<EID> ids = distinct ? new LinkedHashSet<>() : new ArrayList<>();
            for (var slice : slices.values()) {
                for (var event : slice.events()) {
                    var match = matcher.apply(event);
                    if (match == null) continue;
                    for (var id : identities.apply(slice, match)) ids.add(id);
                }
            }
            return fetch(entityType, session, new ArrayList<>(ids), closeAfterUse);
        }
    }
}
