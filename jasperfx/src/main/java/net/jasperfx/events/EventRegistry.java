package net.jasperfx.events;

import net.jasperfx.events.tags.DcbTagMembers;
import net.jasperfx.events.tags.EventTagRule;
import net.jasperfx.events.tags.TagTypeRegistration;
import net.jasperfx.events.tags.TagValueCodec;
import net.jasperfx.internal.ClassLookup;
import net.jasperfx.internal.KeyLookup;
import net.jasperfx.projections.AggregateProjection;
import net.jasperfx.projections.EventFilterable;
import net.jasperfx.projections.ProjectionWrapping;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The store's knowledge of event types and aggregate aliases: JasperFx's {@code EventRegistry}, database-free.
 *
 * <ul>
 *   <li>Event types: {@link #eventMappingFor} builds a mapping on first use (first one in wins, jasperfx#1415);
 *       {@link #mapEventType} pins an alias; {@link #eventMappingForAlias} reads one back by the {@code type}
 *       column.</li>
 *   <li>Class names read back from {@code mt_dotnet_type}: {@link #resolveEventType} caches hits and misses, and a
 *       later registration expires the misses (the generation stamp, #1043).</li>
 *   <li>Aggregate aliases: {@link #aggregateAliasFor} through the {@link #aliasFor} seam, each store keeping its own
 *       persisted naming.</li>
 *   <li>Tag types and tag rules, for Dynamic Consistency Boundaries: {@link #registerTagType}, {@link #tagWith}, and
 *       {@link #applyEventTags}, the one place an event gets the tags its own data names.</li>
 * </ul>
 */
public class EventRegistry {
    // Read on every append and every load, written when a type is first seen: JasperFx's ImHashMap fields (#27).
    private final ClassLookup<EventMapping<?>> eventTypes = new ClassLookup<>();
    private final KeyLookup<String, EventMapping<?>> eventTypesByAlias = new KeyLookup<>();

    private final ClassLookup<String> aliasByAggregateType = new ClassLookup<>();
    private final KeyLookup<String, Class<?>> aggregateTypeByAlias = new KeyLookup<>();
    private final KeyLookup<String, Class<?>> eventTypeByJavaName = new KeyLookup<>();
    // Each unresolvable name, stamped with the generation it was probed under; a later registration expires it.
    // A ConcurrentHashMap on purpose: its keys are stored values (any number of them), it is written on every miss,
    // and it is read only after eventTypeByJavaName missed.
    private final ConcurrentHashMap<String, Long> missedJavaNames = new ConcurrentHashMap<>();
    private final AtomicLong eventTypeGeneration = new AtomicLong();
    private final net.jasperfx.events.upcasting.UpcastingRegistry upcasters = new net.jasperfx.events.upcasting.UpcastingRegistry();

    // The registered event types in the order they were registered, which the lookup above does not keep
    private final CopyOnWriteArrayList<Class<?>> eventTypeOrder = new CopyOnWriteArrayList<>();

    // The ordered snapshot, and the same registrations by type; written together under the lock, read without it
    private final Object tagTypeLock = new Object();
    private volatile List<TagTypeRegistration> tagTypes = List.of();
    private final ClassLookup<TagTypeRegistration> tagTypesByType = new ClassLookup<>();
    private final CopyOnWriteArrayList<EventTagRule> tagRules = new CopyOnWriteArrayList<>();
    private volatile boolean autoDiscoverTagTypes;
    private final boolean refusesUnregisteredTagTypes;

    private volatile StreamIdentity streamIdentity = StreamIdentity.AS_GUID;
    private volatile EventAppendMode appendMode = EventAppendMode.RICH;
    private volatile EventNamingStyle namingStyle = EventNamingStyle.CLASSIC_TYPE_NAME;
    private volatile Clock clock = Clock.systemUTC();
    private volatile Supplier<java.util.UUID> streamIdGenerator = SequentialGuid::nextPostgresOrder;

    public EventRegistry() {
        this(true);
    }

    /** False only for a registry with no store behind it, where nothing could register a tag type or drop a tag. */
    EventRegistry(boolean refusesUnregisteredTagTypes) {
        this.refusesUnregisteredTagTypes = refusesUnregisteredTagTypes;
    }

    /**
     * The upcasts registered for this store's stored events, by the stored event type name each takes
     * (JasperFx's {@code EventRegistry.Upcasters}). A store that reads events asks it before it deserializes one.
     */
    public net.jasperfx.events.upcasting.UpcastingRegistry upcasters() { return upcasters; }

    public StreamIdentity streamIdentity() { return streamIdentity; }
    public void streamIdentity(StreamIdentity streamIdentity) { this.streamIdentity = Objects.requireNonNull(streamIdentity); }

    public EventAppendMode appendMode() { return appendMode; }
    public void appendMode(EventAppendMode appendMode) { this.appendMode = Objects.requireNonNull(appendMode); }

    /** How aliases are derived for types with no {@link EventTypeName} or {@link #mapEventType}. Set it before registering. */
    public EventNamingStyle namingStyle() { return namingStyle; }
    public void namingStyle(EventNamingStyle namingStyle) { this.namingStyle = Objects.requireNonNull(namingStyle); }

    /** The clock that stamps event timestamps (.NET: {@code TimeProvider}). */
    public Clock clock() { return clock; }
    public void clock(Clock clock) { this.clock = Objects.requireNonNull(clock); }

    public Supplier<java.util.UUID> streamIdGenerator() { return streamIdGenerator; }
    public void streamIdGenerator(Supplier<java.util.UUID> generator) { this.streamIdGenerator = Objects.requireNonNull(generator); }

    // ------------------------------------------------------------------ event types

    /** Wrap event data in an {@link Event} stamped with its type's alias and class name, and with the tags its data names. */
    public Event<?> buildEvent(Object eventData) {
        Objects.requireNonNull(eventData, "eventData");
        assertEventData(eventData);
        var event = eventMappingFor(eventData.getClass()).wrap(eventData);
        applyEventTags(event);
        return event;
    }

    /**
     * Refuse a value no application's event is: a number, a string, a {@code UUID}, a boolean or a character, and a
     * collection ({@code Iterable}, {@code Map} or array). Where an event is expected such a value is a slip at the
     * call, most often an expected version, an id or a key among the events of a varargs call, or a list of events
     * handed over as one of them, and it would be stored as an event. A call that takes a collection of events
     * unpacks it first, so this sees each of its events and never the collection. The message names the value's
     * type and what was probably meant, never the value.
     *
     * @throws IllegalArgumentException for such a value
     */
    public static void assertEventData(Object eventData) {
        String meant;
        if (eventData instanceof Number) {
            meant = "If it is the version the stream is expected to be at, call appendExpectingVersion(stream, expectedVersion, events) with a long";
        } else if (eventData instanceof String || eventData instanceof java.util.UUID) {
            meant = "If it is the stream's id or key, it is the first argument of the call and not one of its events";
        } else if (eventData instanceof Boolean || eventData instanceof Character) {
            meant = "Pass the application's own event objects";
        } else if (eventData instanceof Iterable || eventData instanceof java.util.Map || eventData.getClass().isArray()) {
            meant = "An event cannot be a collection: pass the events one by one, or use the call that takes a collection of events";
        } else {
            return;
        }
        throw new IllegalArgumentException("A " + eventData.getClass().getTypeName() + " cannot be appended as an event. " + meant + ".");
    }

    /** The mapping for an event type, built on first use. When two threads race, the first mapping in wins. */
    @SuppressWarnings("unchecked")
    /** True when {@code eventType} is registered already; unlike {@link #eventMappingFor(Class)} it registers nothing. */
    public boolean isEventTypeRegistered(Class<?> eventType) {
        return eventTypes.get(eventType) != null;
    }

    public <T> EventMapping<T> eventMappingFor(Class<T> eventType) {
        var known = eventTypes.get(eventType);
        if (known != null) return (EventMapping<T>) known;

        var built = createMapping(eventType);
        var winner = eventTypes.putIfAbsent(eventType, built);
        if (winner != null) return (EventMapping<T>) winner;

        eventTypeOrder.add(eventType);
        eventTypesByAlias.putIfAbsent(built.alias(), built);
        registerJavaTypeNames(built);
        return built;
    }

    /** Build the mapping for a type seen for the first time. The {@link EventTypeName} annotation wins over the style. */
    protected <T> EventMapping<T> createMapping(Class<T> eventType) {
        if (eventType == Tombstone.class) {
            // A JasperFx type both runtimes have: its stored names are the .NET ones, so that the row equals the
            // one a .NET store writes and each reads the other's
            var tombstone = new EventMapping<>(eventType, namingStyle == EventNamingStyle.FULL_TYPE_NAME ? Tombstone.FULL_NAME : Tombstone.NAME);
            tombstone.javaTypeName(Tombstone.DOTNET_TYPE_NAME);
            return tombstone;
        }
        var named = eventType.getAnnotation(EventTypeName.class);
        var alias = named != null ? named.value() : EventTypeNames.forType(eventType, namingStyle);
        return new EventMapping<>(eventType, alias);
    }

    /**
     * Register an event type. A sealed interface or abstract sealed class registers its concrete permitted subclasses
     * instead, as .NET registers a union's cases: only concrete types are ever stored.
     */
    public void addEventType(Class<?> eventType) {
        var pending = new ArrayDeque<Class<?>>();
        pending.add(eventType);
        while (!pending.isEmpty()) {
            var type = pending.poll();
            var abstractType = type.isInterface() || java.lang.reflect.Modifier.isAbstract(type.getModifiers());
            if (type.isSealed() && abstractType) {
                for (var permitted : type.getPermittedSubclasses()) pending.add(permitted);
            } else {
                eventMappingFor(type);
            }
        }
    }

    /**
     * Store {@code eventType} under {@code alias}, decoupled from its class name: Marten's {@code MapEventType}.
     * Call it before the type is first used.
     *
     * <p>Two types may share an alias, as in Marten: each is written under it, and a row is read as the class its
     * stored class name names when that class is registered ({@link #registeredMappingForJavaName}), else as the type
     * that held the alias first.</p>
     */
    public <T> EventMapping<T> mapEventType(Class<T> eventType, String alias) {
        Objects.requireNonNull(alias, "alias");
        var mapping = eventMappingFor(eventType);
        var previous = mapping.alias();
        mapping.eventTypeName(alias);
        if (previous.equals(alias)) {
            eventTypesByAlias.putIfAbsent(alias, mapping);
            return mapping;
        }

        var holder = eventTypesByAlias.get(alias);
        var heldPrevious = eventTypesByAlias.get(previous) == mapping;
        if (holder == null || holder == mapping) {
            // One swap: no reader finds the mapping under both aliases, or under neither
            eventTypesByAlias.rekey(previous, alias, mapping);
        } else {
            // Another type holds the alias and keeps it for the rows that name no class
            eventTypesByAlias.remove(previous, mapping);
        }
        if (heldPrevious) {
            // The alias this type gave up goes to another type that still carries it
            for (var other : eventTypes.values()) {
                if (other != mapping && other.alias().equals(previous)) {
                    eventTypesByAlias.putIfAbsent(previous, other);
                    break;
                }
            }
        }
        return mapping;
    }

    /** The registered mapping stored under an alias (the {@code type} column), or null. */
    public EventMapping<?> eventMappingForAlias(String alias) {
        return alias == null ? null : eventTypesByAlias.get(alias);
    }

    // ------------------------------------------------------------------ class names read back from storage

    /**
     * The registered mapping of the class stored under {@code javaTypeName}, or null: Marten's
     * {@code TryGetRegisteredMappingForDotNetTypeName}. It loads no class. A row's stored class name picks between
     * the registered types that share one alias.
     */
    public EventMapping<?> registeredMappingForJavaName(String javaTypeName) {
        if (javaTypeName == null || javaTypeName.isEmpty()) return null;
        var type = eventTypeByJavaName.get(javaTypeName);
        return type == null ? null : eventTypes.get(type);
    }

    /**
     * The class a stored class name refers to, or null when nothing can load it. Registered types are known by their
     * binary and canonical names. A probe that finds nothing is cached until the next registration.
     */
    public Class<?> resolveEventType(String javaTypeName) {
        if (javaTypeName == null || javaTypeName.isEmpty()) return null;

        var known = eventTypeByJavaName.get(javaTypeName);
        if (known != null) return known;

        // Read before the probe: a registration landing during the probe moves the generation past this stamp,
        // so the miss about to be recorded is already stale and the next read asks again.
        var generation = eventTypeGeneration.get();
        var missedUnder = missedJavaNames.get(javaTypeName);
        if (missedUnder != null && missedUnder == generation) return null;

        var type = loadEventType(javaTypeName);
        if (type == null) {
            missedJavaNames.put(javaTypeName, generation);
            return null;
        }

        missedJavaNames.remove(javaTypeName);
        var winner = eventTypeByJavaName.putIfAbsent(javaTypeName, type);
        return winner != null ? winner : type;
    }

    /** As {@link #resolveEventType}, but refuses a name nothing can load. */
    public Class<?> typeForJavaName(String javaTypeName) {
        var type = resolveEventType(javaTypeName);
        if (type == null) throw new UnknownEventTypeException(javaTypeName);
        return type;
    }

    /** The seam a store overrides to recognize a moved or renamed class. The default loads by binary name. */
    protected Class<?> loadEventType(String javaTypeName) {
        var loader = Thread.currentThread().getContextClassLoader();
        try {
            return Class.forName(javaTypeName, false, loader != null ? loader : EventRegistry.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            // Marten's EventGraph.LoadEventType: a tombstone is known by its .NET name, whichever runtime wrote it
            return Tombstone.isStoredTypeName(javaTypeName) ? Tombstone.class : null;
        }
    }

    /** Record a mapping's names for {@link #resolveEventType}, and expire every cached miss. */
    protected final void registerJavaTypeNames(EventMapping<?> mapping) {
        var type = mapping.eventType();
        eventTypeByJavaName.put(mapping.javaTypeName(), type);
        eventTypeByJavaName.put(type.getName(), type);
        if (type.getCanonicalName() != null) eventTypeByJavaName.put(type.getCanonicalName(), type);
        // After the seeding, so that a reader that sees the new generation also sees the names
        eventTypeGeneration.incrementAndGet();
    }

    // ------------------------------------------------------------------ tag types

    /** The registered tag types in registration order: a snapshot that a later registration never changes. */
    public List<TagTypeRegistration> tagTypes() { return tagTypes; }

    /** The registration of a tag type, or null when it was never registered. */
    public TagTypeRegistration findTagType(Class<?> tagType) { return tagTypesByType.get(tagType); }

    /** Registers a strong-typed identifier as a tag type; {@link #defaultTagTableSuffixFor} names its table. */
    public TagTypeRegistration registerTagType(Class<?> tagType) {
        return registerTagType(tagType, null);
    }

    /**
     * Registers a strong-typed identifier as a tag type. The first registration of a tag type wins and is what comes
     * back.
     *
     * @param tableSuffix names the tag's table, or null for the default
     * @throws IllegalArgumentException when the type wraps no single value, or the suffix is blank
     */
    public TagTypeRegistration registerTagType(Class<?> tagType, String tableSuffix) {
        Objects.requireNonNull(tagType, "tagType");
        assertUsableTableSuffix(tableSuffix);
        var existing = findTagType(tagType);
        if (existing != null) return existing;
        return addTagType(TagTypeRegistration.create(tagType, tableSuffix != null ? tableSuffix : defaultTagTableSuffixFor(tagType)));
    }

    /** As {@link #registerTagType(Class, Class, Function, String)} with the default suffix. */
    public <TAG, V> TagTypeRegistration registerTagType(Class<TAG> tagType, Class<V> valueType, Function<? super TAG, ? extends V> unwrapper) {
        return registerTagType(tagType, valueType, unwrapper, null);
    }

    /**
     * Registers a tag type of any shape, with an explicit read of its value.
     *
     * @throws IllegalStateException when the tag type is registered already with another type of value
     */
    public <TAG, V> TagTypeRegistration registerTagType(Class<TAG> tagType, Class<V> valueType,
                                                        Function<? super TAG, ? extends V> unwrapper, String tableSuffix) {
        Objects.requireNonNull(tagType, "tagType");
        Objects.requireNonNull(unwrapper, "unwrapper");
        assertUsableTableSuffix(tableSuffix);
        var wanted = TagTypeRegistration.fromUnwrapper(tagType, valueType, unwrapper,
            tableSuffix != null ? tableSuffix : defaultTagTableSuffixFor(tagType));
        var registration = addTagType(wanted);
        // Another type of value is a conflict and not a repeat: keeping the first would leave this read unused
        if (registration.simpleType() != wanted.simpleType()) {
            throw new IllegalStateException("The tag type " + tagType.getName() + " is already registered with the inner type "
                + registration.simpleType().getName() + ", so it cannot be registered again with " + wanted.simpleType().getName() + ".");
        }
        return registration;
    }

    /** Adds a registration built elsewhere. The first registration of a tag type wins and is what comes back. */
    protected TagTypeRegistration addTagType(TagTypeRegistration registration) {
        synchronized (tagTypeLock) {
            var existing = tagTypesByType.putIfAbsent(registration.tagType(), registration);
            if (existing != null) return existing;
            var added = new ArrayList<>(tagTypes);
            added.add(registration);
            tagTypes = List.copyOf(added);
            return registration;
        }
    }

    /** The suffix of a tag type registered without one. It names a persisted table, so it is the store's to decide. */
    protected String defaultTagTableSuffixFor(Class<?> tagType) {
        return TagTypeRegistration.defaultTableSuffix(tagType);
    }

    private static void assertUsableTableSuffix(String tableSuffix) {
        if (tableSuffix != null && tableSuffix.isBlank()) {
            throw new IllegalArgumentException("An empty tag table suffix would name a table every tag type registered that way would share. "
                + "Pass a suffix, or null for the tag type's own name.");
        }
    }

    /** What keeps a tag type declared a stream identity from being one in this store, as messages; empty when nothing does. */
    public List<String> validateStreamIdentityTags() {
        var problems = new ArrayList<String>();
        for (var registration : tagTypes) {
            if (!registration.isStreamIdentity()) continue;
            if (streamIdentity == StreamIdentity.AS_STRING || registration.simpleType() == java.util.UUID.class) continue;
            problems.add("The tag type " + registration.tagType().getName() + " is declared a stream identity, but it wraps "
                + registration.simpleType().getName() + " and this store's streams are keyed by UUID. Only a UUID tag can be a stream "
                + "identity here: use StreamIdentity.AS_STRING, or keep it a plain tag.");
        }
        return problems;
    }

    /**
     * Whether {@link #discoverTagTypesFrom} registers the tag types it can find. False here; each store has its own
     * default, because a tag type is a table.
     */
    public boolean autoDiscoverTagTypes() { return autoDiscoverTagTypes; }
    public void autoDiscoverTagTypes(boolean value) { this.autoDiscoverTagTypes = value; }

    /**
     * Registers the tag types a store can find by itself, when {@link #autoDiscoverTagTypes} is on: the strong-typed
     * identity of each aggregate projection, for its aggregate, and then the type of each {@link DcbTag} member of the
     * event types of the projections and of the registry. A registered tag type is left as it is. A store calls this
     * once its projections are known and before it builds its schema.
     *
     * @param projections the store's projections; anything that is no aggregate projection has only its event types read
     * @param warnings told of a tag type that was passed over and why; what is simply no tag type is not worth a word
     * @return the tag types this call registered
     */
    public List<TagTypeRegistration> discoverTagTypesFrom(Iterable<?> projections, BiConsumer<String, Throwable> warnings) {
        Objects.requireNonNull(projections, "projections");
        if (!autoDiscoverTagTypes) return List.of();

        var discovered = new ArrayList<TagTypeRegistration>();
        var eventTypesToRead = new LinkedHashSet<Class<?>>();
        for (var given : projections) {
            var projection = given instanceof ProjectionWrapping wrapping ? wrapping.innerProjection() : given;
            if (projection instanceof AggregateProjection aggregate) {
                discoverIdentity(aggregate, warnings, discovered);
                eventTypesToRead.addAll(aggregate.allEventTypes());
            }
            if (projection instanceof EventFilterable filterable) eventTypesToRead.addAll(filterable.includedEventTypes());
        }
        eventTypesToRead.addAll(knownEventTypes());
        for (var eventType : eventTypesToRead) discoverMemberTypes(eventType, warnings, discovered);
        return List.copyOf(discovered);
    }

    /** The event types this registry knows, in the order they were registered. */
    protected List<Class<?>> knownEventTypes() { return List.copyOf(eventTypeOrder); }

    private void discoverIdentity(AggregateProjection projection, BiConsumer<String, Throwable> warnings, List<TagTypeRegistration> discovered) {
        var identityType = projection.identityType();
        if (identityType == null || TagValueCodec.isSupportedValueType(identityType) || findTagType(identityType) != null) return;

        TagTypeRegistration registration;
        try {
            registration = TagTypeRegistration.create(identityType, defaultTagTableSuffixFor(identityType));
        } catch (IllegalArgumentException e) {
            return; // an identity that is no strong-typed identifier is the ordinary case
        }
        if (!TagValueCodec.isSupportedValueType(registration.simpleType())) {
            warnings.accept("Not registering " + identityType.getName() + ", the identity of the aggregate " + projection.aggregateType().getName()
                + ", as an event tag type: it wraps a " + registration.simpleType().getName() + ", and a tag value must be one of "
                + TagValueCodec.supportedTypeNames(), null);
            return;
        }
        registration.forAggregate(projection.aggregateType());
        if (addTagType(registration) == registration) discovered.add(registration);
    }

    private void discoverMemberTypes(Class<?> eventType, BiConsumer<String, Throwable> warnings, List<TagTypeRegistration> discovered) {
        List<DcbTagMembers.DcbTagMember> members;
        try {
            members = DcbTagMembers.of(eventType);
        } catch (IllegalStateException e) {
            // Refused when the event is built; it is not this pass's to throw
            warnings.accept("Unable to read the @DcbTag members of event type " + eventType.getName() + " to discover their tag types", e);
            return;
        }
        for (var member : members) {
            var tagType = member.tagType();
            // A raw value is never a tag of its own
            if (TagValueCodec.isSupportedValueType(tagType) || findTagType(tagType) != null) continue;
            try {
                var registration = TagTypeRegistration.create(tagType, defaultTagTableSuffixFor(tagType));
                if (!TagValueCodec.isSupportedValueType(registration.simpleType())) {
                    warnings.accept("Not registering " + tagType.getName() + ", the tag type of @DcbTag member " + member + ", as an event tag type: it wraps a "
                        + registration.simpleType().getName() + ", and a tag value must be one of " + TagValueCodec.supportedTypeNames(), null);
                    continue;
                }
                if (addTagType(registration) == registration) discovered.add(registration);
            } catch (IllegalArgumentException e) {
                warnings.accept("Unable to automatically register " + tagType.getName() + ", the tag type of @DcbTag member " + member
                    + ", as an event tag type. Register it explicitly with " + TagTypeRegistration.registrationLine(tagType, null, null), e);
            }
        }
    }

    // ------------------------------------------------------------------ tags from an event's own data

    /**
     * Derives a tag from the data of every event of a type, of the classes that extend it or of those that implement
     * it. Return null to leave an event untagged. A tag type already on the event is left alone.
     */
    public <E> void tagWith(Class<E> eventType, Function<? super E, ?> rule) {
        addTagRule(EventTagRule.forEvents(eventType, null, rule));
    }

    /** As {@link #tagWith(Class, Function)}, and says which type of tag the rule produces, so that it can be listed. */
    public <E, TAG> void tagWith(Class<E> eventType, Class<TAG> tagType, Function<? super E, ? extends TAG> rule) {
        addTagRule(EventTagRule.forEvents(eventType, Objects.requireNonNull(tagType, "tagType"), rule));
    }

    /** Derives every tag of every event from one rule. Return null or nothing for an event with no tags. */
    public void tagEventsBy(Function<Object, ? extends Iterable<?>> tagger) {
        addTagRule(EventTagRule.storeWide(tagger));
    }

    protected final void addTagRule(EventTagRule rule) { tagRules.add(rule); }

    /** The tag rules in registration order. */
    public List<EventTagRule> tagRules() { return List.copyOf(tagRules); }

    /** The tag types the rules that say so add to an event type, in registration order, each once. */
    public List<Class<?>> tagTypesFromRules(Class<?> eventType) {
        var types = new LinkedHashSet<Class<?>>();
        for (var rule : tagRules) {
            if (rule.tagType() != null && rule.eventType() != null && rule.eventType().isAssignableFrom(eventType)) types.add(rule.tagType());
        }
        return List.copyOf(types);
    }

    /**
     * Adds every tag an event's own data names, and refuses a tag the store could not store. In order, each source
     * leaving alone a tag type that is on the event already: the tags on the event, its {@link DcbTag} members, and the
     * tag rules in registration order. Applying it again adds nothing.
     *
     * @throws IllegalStateException when a tag, or a {@link DcbTag} member, is of a type that is not registered
     */
    public void applyEventTags(Event<?> event) {
        var data = event.data();
        var existing = event.tags();
        if (existing != null && refusesUnregisteredTagTypes) {
            for (var tag : existing) {
                if (findTagType(tag.tagType()) == null) {
                    throw new IllegalStateException("An event of type " + data.getClass().getName() + " is tagged with " + tag.tagType().getName()
                        + ", which is not a registered tag type. A tag the store does not know cannot be stored or queried, so the tag would be "
                        + "silently dropped on write. Register it when configuring the store:\n\n    "
                        + TagTypeRegistration.registrationLine(tag.tagType(), null, null));
                }
            }
        }

        var members = DcbTagMembers.of(data.getClass());
        if (!members.isEmpty()) {
            // Two members of one tag type both add their value: only the tags from before the members win
            var before = existing == null ? List.<EventTag>of() : List.copyOf(existing);
            for (var member : members) {
                if (refusesUnregisteredTagTypes && findTagType(member.tagType()) == null) throw unregisteredMember(member);
                var value = member.read(data);
                if (value == null || hasTagType(before, member.tagType())) continue;
                var tag = new EventTag(member.tagType(), value);
                if (event.tags() == null || !event.tags().contains(tag)) event.addTag(tag);
            }
        }

        for (var rule : tagRules) {
            for (var tag : rule.resolve(data)) {
                if (hasTagType(event.tags(), tag.getClass())) continue;
                if (refusesUnregisteredTagTypes && findTagType(tag.getClass()) == null) {
                    throw new IllegalStateException("The tag rule for '" + rule.description() + "' produced a tag of type '" + tag.getClass().getName()
                        + "', which is not a registered tag type. A tag the store does not know cannot be stored or queried, so this would "
                        + "silently write nothing. Call registerTagType(" + tag.getClass().getSimpleName() + ".class) when configuring the store.");
                }
                event.addTag(new EventTag(tag.getClass(), tag));
            }
        }
    }

    private static IllegalStateException unregisteredMember(DcbTagMembers.DcbTagMember member) {
        return new IllegalStateException("@DcbTag on " + member.declaringType().getName() + "." + member.memberName() + " names the tag type "
            + member.tagType().getName() + ", which is not a registered tag type. A tag the store does not know cannot be stored or queried, so "
            + "this would silently write nothing. A @DcbTag member's type is only registered for you when autoDiscoverTagTypes is on and the event "
            + "type was known to the store when it was built (registered with addEventType, or handled by a registered projection); otherwise "
            + "register it when configuring the store:\n\n    " + TagTypeRegistration.registrationLine(member.tagType(), null, null));
    }

    private static boolean hasTagType(List<EventTag> tags, Class<?> tagType) {
        if (tags == null) return false;
        for (var tag : tags) if (tag.tagType() == tagType) return true;
        return false;
    }

    // ------------------------------------------------------------------ aggregate aliases

    /** The persisted alias of an aggregate type, through {@link #aliasFor}, cached. The first type to claim an alias keeps it. */
    public String aggregateAliasFor(Class<?> aggregateType) {
        var alias = aliasByAggregateType.get(aggregateType);
        if (alias != null) return alias;

        alias = aliasByAggregateType.computeIfAbsent(aggregateType, this::aliasFor);
        aggregateTypeByAlias.putIfAbsent(alias, aggregateType);
        return alias;
    }

    /** The store's naming of aggregate types. Each store overrides it: the alias is persisted, and stores differ on purpose. */
    protected String aliasFor(Class<?> aggregateType) {
        throw new UnsupportedOperationException("Override in a derived class to support aggregate alias resolution.");
    }

    /** The seam for an alias nothing in this process has written yet. */
    protected Class<?> findAggregateType(String aggregateTypeName) {
        return null;
    }

    /** The aggregate type for an alias, or null. A miss is never cached. */
    public Class<?> tryResolveAggregateType(String aggregateTypeName) {
        if (aggregateTypeName == null || aggregateTypeName.isEmpty()) return null;
        var known = aggregateTypeByAlias.get(aggregateTypeName);
        if (known != null) return known;
        var found = findAggregateType(aggregateTypeName);
        if (found == null) return null;
        var winner = aggregateTypeByAlias.putIfAbsent(aggregateTypeName, found);
        return winner != null ? winner : found;
    }

    /** As {@link #tryResolveAggregateType}, but refuses an unknown alias. */
    public Class<?> aggregateTypeFor(String aggregateTypeName) {
        var type = tryResolveAggregateType(aggregateTypeName);
        if (type == null) throw new IllegalArgumentException("Unknown aggregate type name '" + aggregateTypeName + "'.");
        return type;
    }
}
