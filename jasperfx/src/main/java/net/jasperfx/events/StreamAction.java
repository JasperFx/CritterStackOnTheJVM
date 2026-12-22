package net.jasperfx.events;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PrimitiveIterator;
import java.util.UUID;
import java.util.function.Function;

/**
 * The events a unit of work starts or appends to one stream: JasperFx's {@code StreamAction}, database-free.
 * {@link #prepareEvents} stamps versions, sequences, ids, tenant, timestamps and session metadata before the append,
 * and enforces the expected version.
 *
 * <p>Deviations: a factory taking built events takes {@link Event}s (.NET: {@code IEvent}); sequences are a
 * {@link PrimitiveIterator.OfLong} (.NET: {@code Queue<long>}); {@code For} is {@link #forEvents} ({@code for} is a
 * Java keyword); tombstone actions are left to the store.</p>
 */
public class StreamAction {
    private final List<Event<?>> events = new ArrayList<>();
    private UUID id;
    private final String key;
    private final StreamActionType actionType;
    private String tenantId;
    private Class<?> aggregateType;
    private String aggregateTypeName;
    private Long expectedVersionOnServer;
    private long version;
    private boolean alwaysEnforceConsistency;
    private Instant timestamp;
    private Instant created;

    public StreamAction(UUID stream, StreamActionType actionType) {
        this(stream, null, actionType);
    }

    public StreamAction(String stream, StreamActionType actionType) {
        this(null, stream, actionType);
    }

    protected StreamAction(UUID id, String key, StreamActionType actionType) {
        this.id = id;
        this.key = key;
        this.actionType = actionType;
    }

    public UUID id() { return id; }
    protected void id(UUID id) { this.id = id; }

    public String key() { return key; }

    public StreamActionType actionType() { return actionType; }

    public Class<?> aggregateType() { return aggregateType; }
    public StreamAction aggregateType(Class<?> aggregateType) { this.aggregateType = aggregateType; return this; }

    /** The store's alias for {@link #aggregateType()}, set by {@link #prepareEvents}. */
    public String aggregateTypeName() { return aggregateTypeName; }

    public String tenantId() { return tenantId; }

    /** Set the tenant, on this action and on every event already in it. */
    public StreamAction tenantId(String tenantId) {
        this.tenantId = tenantId;
        for (var event : events) event.tenantId(tenantId);
        return this;
    }

    public List<Event<?>> events() { return Collections.unmodifiableList(events); }

    /** The version the stream must be at for the append to go ahead; null for no check. */
    public Long expectedVersionOnServer() { return expectedVersionOnServer; }
    public StreamAction expectedVersionOnServer(Long expected) { this.expectedVersionOnServer = expected; return this; }

    /** The stream's version after this action: the last event's, once prepared. */
    public long version() { return version; }
    public StreamAction version(long version) { this.version = version; return this; }

    public boolean alwaysEnforceConsistency() { return alwaysEnforceConsistency; }
    public StreamAction alwaysEnforceConsistency(boolean value) { this.alwaysEnforceConsistency = value; return this; }

    public Instant timestamp() { return timestamp; }
    protected void timestamp(Instant timestamp) { this.timestamp = timestamp; }

    public Instant created() { return created; }
    protected void created(Instant created) { this.created = created; }

    public StreamAction addEvents(List<? extends Event<?>> toAdd) {
        for (var event : toAdd) addEvent(event);
        return this;
    }

    /** Add an event, stamping it with this stream's identity and tenant, and an id if it has none. */
    public StreamAction addEvent(Event<?> event) {
        if (event.id() == null) event.id(SequentialGuid.nextPostgresOrder());
        event.streamId(id);
        event.streamKey(key);
        event.tenantId(tenantId);
        events.add(event);
        return this;
    }

    // ------------------------------------------------------------------ factories

    public static StreamAction start(EventRegistry registry, UUID streamId, Object... events) {
        if (events.length == 0) throw new EmptyEventStreamException(streamId);
        return new StreamAction(streamId, StreamActionType.START).addEvents(build(registry, events));
    }

    public static StreamAction start(UUID streamId, Event<?>... events) {
        if (events.length == 0) throw new EmptyEventStreamException(streamId);
        return new StreamAction(streamId, StreamActionType.START).addEvents(Arrays.asList(events));
    }

    public static StreamAction start(EventRegistry registry, String streamKey, Object... events) {
        if (events.length == 0) throw new EmptyEventStreamException(streamKey);
        return new StreamAction(streamKey, StreamActionType.START).addEvents(build(registry, events));
    }

    public static StreamAction start(String streamKey, Event<?>... events) {
        if (events.length == 0) throw new EmptyEventStreamException(streamKey);
        return new StreamAction(streamKey, StreamActionType.START).addEvents(Arrays.asList(events));
    }

    public static StreamAction append(EventRegistry registry, UUID streamId, Object... events) {
        return new StreamAction(streamId, StreamActionType.APPEND).addEvents(build(registry, events));
    }

    public static StreamAction append(UUID streamId, Event<?>... events) {
        return new StreamAction(streamId, StreamActionType.APPEND).addEvents(Arrays.asList(events));
    }

    public static StreamAction append(EventRegistry registry, String streamKey, Object... events) {
        return new StreamAction(streamKey, StreamActionType.APPEND).addEvents(build(registry, events));
    }

    /** Built events for a string-keyed stream, ordered by version, as .NET has always ordered them. */
    public static StreamAction append(String streamKey, Event<?>... events) {
        var ordered = new ArrayList<>(Arrays.asList(events));
        ordered.sort(Comparator.comparingLong(Event::version));
        return new StreamAction(streamKey, StreamActionType.APPEND).addEvents(ordered);
    }

    /** An action for events already read from a stream: a start when the first is version 1. JasperFx's {@code For}. */
    public static StreamAction forEvents(UUID streamId, List<? extends Event<?>> events) {
        var type = events.get(0).version() == 1 ? StreamActionType.START : StreamActionType.APPEND;
        return new StreamAction(streamId, type).addEvents(events);
    }

    public static StreamAction forEvents(String streamKey, List<? extends Event<?>> events) {
        var type = events.get(0).version() == 1 ? StreamActionType.START : StreamActionType.APPEND;
        return new StreamAction(streamKey, type).addEvents(events);
    }

    public static StreamAction forReference(UUID streamId, String tenantId) {
        return new StreamAction(streamId, StreamActionType.APPEND).tenantId(tenantId);
    }

    public static StreamAction forReference(String streamKey, String tenantId) {
        return new StreamAction(streamKey, StreamActionType.APPEND).tenantId(tenantId);
    }

    private static List<Event<?>> build(EventRegistry registry, Object[] data) {
        var built = new ArrayList<Event<?>>(data.length);
        for (var d : data) built.add(registry.buildEvent(d));
        return built;
    }

    // ------------------------------------------------------------------ preparing an append

    /**
     * Stamp the events before they are appended, and check the expected version.
     *
     * @param currentVersion the stream's version on the server; 0 when the stream does not exist
     * @param sequences      sequence numbers reserved for a rich append, one per event
     * @throws EventStreamUnexpectedMaxEventIdException when the stream is not at the expected version
     */
    public void prepareEvents(long currentVersion, EventRegistry registry, PrimitiveIterator.OfLong sequences, MetadataContext session) {
        var now = registry.clock().instant();
        if (aggregateType != null) aggregateTypeName = registry.aggregateAliasFor(aggregateType);

        // Augment the events before checking expected versions
        if (registry.appendMode() == EventAppendMode.RICH) {
            applyRichMetadata(currentVersion, sequences, session, now);
        } else {
            applyQuickMetadata(session, now);
            if (actionType == StreamActionType.START) expectedVersionOnServer = 0L;
            // In this case we "know" what the versions should be, so set them now
            if (expectedVersionOnServer != null) {
                var i = expectedVersionOnServer;
                for (var e : events) e.version(++i);
            }
        }

        if (currentVersion != 0) {
            // Optimistic concurrency
            if (expectedVersionOnServer != null && currentVersion != expectedVersionOnServer) {
                throw new EventStreamUnexpectedMaxEventIdException(key != null ? key : id, aggregateType, expectedVersionOnServer, currentVersion);
            }
            expectedVersionOnServer = currentVersion;
        } else if (expectedVersionOnServer != null && expectedVersionOnServer != 0) {
            // An append with an expected version to a stream that does not exist
            throw new EventStreamUnexpectedMaxEventIdException(key != null ? key : id, aggregateType, expectedVersionOnServer, currentVersion);
        }

        version = events.get(events.size() - 1).version();
    }

    private void applyQuickMetadata(MetadataContext session, Instant now) {
        for (var event : events) {
            if (event.id() == null) event.id(SequentialGuid.nextPostgresOrder());
            event.tenantId(session.tenantId());
            if (event.timestamp() == null) event.timestamp(now);
            processMetadata(event, session);
        }
    }

    private void applyRichMetadata(long currentVersion, PrimitiveIterator.OfLong sequences, MetadataContext session, Instant now) {
        var i = currentVersion;
        for (var event : events) {
            event.version(++i);
            if (event.id() == null) event.id(SequentialGuid.nextPostgresOrder());
            if (sequences != null && sequences.hasNext()) event.sequence(sequences.nextLong());
            if (event.tenantId() == null || event.tenantId().isEmpty()) event.tenantId(session.tenantId());
            if (event.timestamp() == null) event.timestamp(now);
            processMetadata(event, session);
        }
    }

    private static void processMetadata(Event<?> event, MetadataContext metadata) {
        if (metadata.causationIdEnabled() && event.causationId() == null) event.causationId(metadata.causationId());
        if (metadata.correlationIdEnabled() && event.correlationId() == null) event.correlationId(metadata.correlationId());
        if (metadata.userNameEnabled() && event.userName() == null) event.userName(metadata.currentUserName());
        if (!metadata.headersEnabled()) return;
        Map<String, Object> headers = metadata.headers();
        if (headers == null || headers.isEmpty()) return;
        for (var header : headers.entrySet()) event.withHeader(header.getKey(), header.getValue());
    }

    /** Whether this action starts its stream: a start, or an append whose first event is version 1. */
    public boolean isStarting() {
        return actionType == StreamActionType.START || events.get(0).version() == 1;
    }

    /** JasperFx's {@code StreamAction.CreateAggregateIdentitySource<TId>}. */
    public static <ID> Function<StreamAction, ID> identitySourceFor(Class<ID> identityType) {
        return IdentitySource.forType(identityType, StreamAction::id, StreamAction::key);
    }

    /** A follow-on append expecting this action's resulting version. */
    public StreamAction fastForward() {
        if (events.isEmpty()) return this;
        return new StreamAction(id, key, StreamActionType.APPEND).tenantId(tenantId).expectedVersionOnServer(version);
    }
}
