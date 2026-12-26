package net.jasperfx.events;

import net.jasperfx.internal.ClassLookup;
import net.jasperfx.internal.KeyLookup;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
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

    private volatile StreamIdentity streamIdentity = StreamIdentity.AS_GUID;
    private volatile EventAppendMode appendMode = EventAppendMode.RICH;
    private volatile EventNamingStyle namingStyle = EventNamingStyle.CLASSIC_TYPE_NAME;
    private volatile Clock clock = Clock.systemUTC();
    private volatile Supplier<java.util.UUID> streamIdGenerator = SequentialGuid::nextPostgresOrder;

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

    /** Wrap event data in an {@link Event} stamped with its type's alias and class name. */
    public Event<?> buildEvent(Object eventData) {
        Objects.requireNonNull(eventData, "eventData");
        assertEventData(eventData);
        return eventMappingFor(eventData.getClass()).wrap(eventData);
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
