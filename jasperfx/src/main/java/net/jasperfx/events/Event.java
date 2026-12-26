package net.jasperfx.events;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * An event and its metadata: JasperFx's {@code Event<T>}, and its static {@code Event} helpers ({@link #of}). Setters
 * are fluent and share the getter's name, so building one reads like a C# object initializer:
 * {@code Event.of(data).version(3).streamId(id)}.
 *
 * <p>Equality is by {@link #id()}, as in .NET.</p>
 */
public class Event<T> implements EventEnvelope<T> {
    private T data;
    private UUID id = UUID.randomUUID();
    private long version;
    private long sequence;
    private UUID streamId;
    private String streamKey;
    private Instant timestamp;
    private String tenantId = StorageConstants.DEFAULT_TENANT_ID;
    private String eventTypeName;
    private String javaTypeName;
    private String causationId;
    private String correlationId;
    private String userName;
    private Map<String, Object> headers;
    private List<EventTag> tags;
    private boolean archived;
    private boolean skipped;
    private String aggregateTypeName;
    // The position the event had among the events of one inline pass, which orders events that have no sequence
    // yet (JasperFx's IInlineOrdinal). Set by EventSlice.markInlineOrder; never stored.
    private Integer inlineOrdinal;

    public Event(T data) {
        this.data = Objects.requireNonNull(data, "data");
    }

    /** Wrap event data. JasperFx's {@code Event.For(data)}. */
    public static <T> Event<T> of(T data) {
        return new Event<>(data);
    }

    /** Wrap event data for a tenant. JasperFx's {@code Event.For(tenantId, data)}. */
    public static <T> Event<T> of(String tenantId, T data) {
        return new Event<>(data).tenantId(tenantId);
    }

    @Override public T data() { return data; }
    public Event<T> data(T data) { this.data = Objects.requireNonNull(data, "data"); return this; }

    @Override public UUID id() { return id; }
    public Event<T> id(UUID id) { this.id = id; return this; }

    @Override public long version() { return version; }
    public Event<T> version(long version) { this.version = version; return this; }

    @Override public long sequence() { return sequence; }
    public Event<T> sequence(long sequence) { this.sequence = sequence; return this; }

    @Override public UUID streamId() { return streamId; }
    public Event<T> streamId(UUID streamId) { this.streamId = streamId; return this; }

    @Override public String streamKey() { return streamKey; }
    public Event<T> streamKey(String streamKey) { this.streamKey = streamKey; return this; }

    @Override public Instant timestamp() { return timestamp; }
    public Event<T> timestamp(Instant timestamp) { this.timestamp = timestamp; return this; }

    /** JasperFx's {@code AtTimestamp}. */
    public Event<T> atTimestamp(Instant timestamp) { return timestamp(timestamp); }

    @Override public String tenantId() { return tenantId; }
    public Event<T> tenantId(String tenantId) { this.tenantId = tenantId; return this; }

    /** The data's runtime class (.NET: the static {@code T}; the JVM erases it). */
    @Override public Class<?> eventType() { return data.getClass(); }

    @Override public String eventTypeName() { return eventTypeName; }
    public Event<T> eventTypeName(String eventTypeName) { this.eventTypeName = eventTypeName; return this; }

    @Override public String javaTypeName() { return javaTypeName; }
    public Event<T> javaTypeName(String javaTypeName) { this.javaTypeName = javaTypeName; return this; }

    @Override public String causationId() { return causationId; }
    public Event<T> causationId(String causationId) { this.causationId = causationId; return this; }

    @Override public String correlationId() { return correlationId; }
    public Event<T> correlationId(String correlationId) { this.correlationId = correlationId; return this; }

    @Override public String userName() { return userName; }
    public Event<T> userName(String userName) { this.userName = userName; return this; }

    @Override public Map<String, Object> headers() { return headers; }
    public Event<T> headers(Map<String, Object> headers) { this.headers = headers; return this; }

    /** Set one header. JasperFx's {@code SetHeader} / {@code WithHeader}. */
    public Event<T> withHeader(String key, Object value) {
        if (headers == null) headers = new HashMap<>();
        headers.put(key, value);
        return this;
    }

    @Override public boolean isArchived() { return archived; }
    public Event<T> archived(boolean archived) { this.archived = archived; return this; }

    @Override public boolean isSkipped() { return skipped; }
    public Event<T> skipped(boolean skipped) { this.skipped = skipped; return this; }

    @Override public String aggregateTypeName() { return aggregateTypeName; }
    public Event<T> aggregateTypeName(String aggregateTypeName) { this.aggregateTypeName = aggregateTypeName; return this; }

    @Override public List<EventTag> tags() { return tags == null ? null : Collections.unmodifiableList(tags); }

    /** Tag the event with a value, tagged as its runtime class. Refuses a collection: use {@link #withTags}. */
    public Event<T> withTag(Object tag) {
        assertNotACollection(tag);
        return addTag(new EventTag(tag.getClass(), tag));
    }

    /** Tag the event with a value, tagged as {@code tagType}. */
    public <TAG> Event<T> withTag(Class<TAG> tagType, TAG tag) {
        assertNotACollection(tag);
        return addTag(new EventTag(tagType, tag));
    }

    /** Tag the event with every element of {@code tags}, each as its runtime class (jasperfx#1418). */
    public Event<T> withTags(Iterable<?> tags) {
        Objects.requireNonNull(tags, "tags");
        for (var tag : tags) assertNotACollection(tag);
        for (var tag : tags) withTag(tag);
        return this;
    }

    public Event<T> addTag(EventTag tag) {
        if (tags == null) tags = new ArrayList<>();
        tags.add(tag);
        return this;
    }

    /** Replace the tags with exactly these, once each, as read back from the store (jasperfx#1318). */
    public Event<T> replaceTags(Iterable<EventTag> tags) {
        Objects.requireNonNull(tags, "tags");
        var replacement = new ArrayList<EventTag>();
        for (var tag : tags) if (!replacement.contains(tag)) replacement.add(tag);
        this.tags = replacement;
        return this;
    }

    private static void assertNotACollection(Object tag) {
        Objects.requireNonNull(tag, "tag");
        if (tag instanceof Iterable<?> || tag.getClass().isArray()) {
            throw new IllegalArgumentException("withTag() was given a collection (" + tag.getClass().getName()
                    + "), which would tag the event with the collection itself. Use withTags() to tag the event with each element.");
        }
    }

    /**
     * A new event carrying {@code data} and this event's identity and metadata: id, sequence, version, stream,
     * tenant, timestamp, headers, correlation and causation. JasperFx's {@code CloneEventWithNewData} /
     * {@code WithData}.
     */
    public <U> Event<U> withData(U data) {
        var clone = new Event<>(data)
                .id(id).sequence(sequence).tenantId(tenantId).version(version)
                .streamId(streamId).streamKey(streamKey).timestamp(timestamp).headers(headers)
                .correlationId(correlationId).causationId(causationId);
        // a copy folds right behind its source in an inline pass, as it does in the daemon where it shares the
        // source's sequence
        clone.inlineOrdinal(inlineOrdinal);
        return clone;
    }

    Integer inlineOrdinal() { return inlineOrdinal; }

    void inlineOrdinal(Integer inlineOrdinal) { this.inlineOrdinal = inlineOrdinal; }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (other == null || other.getClass() != getClass()) return false;
        return Objects.equals(id, ((Event<?>) other).id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }

    @Override
    public String toString() {
        return "Event{" + (eventTypeName != null ? eventTypeName : data.getClass().getSimpleName()) + ", version=" + version
                + ", sequence=" + sequence + ", stream=" + (streamKey != null ? streamKey : streamId) + "}";
    }
}
