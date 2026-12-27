package net.jasperfx.events.tags;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.StreamIdentity;

/**
 * The {@link EventBoundary} of every store: JasperFx's {@code EventBoundary<T>}. A store builds one from what its fetch
 * read. Nothing here reads from the store, and nothing here checks anything: an append names no expected version, and
 * the check of the boundary at the save is the store's.
 *
 * @param <T> the aggregate type
 */
public final class TaggedEventBoundary<T> implements EventBoundary<T> {
    /**
     * The appends of the session the boundary was fetched through, which decide the tenant of what it appends. A
     * stream is a {@code UUID} or a {@code String}, as the store names its streams.
     */
    public interface Streams {
        /** Append to a stream that may be stored already, or pending in the session. */
        StreamAction append(Object stream, Event<?> event);

        /** Start a stream. */
        StreamAction startStream(Object stream, Event<?> event);
    }

    private final Streams streams;
    private final EventRegistry registry;
    private final Supplier<UUID> newStreamId;
    private final T aggregate;
    private final List<Event<?>> events;
    private final long lastSeenSequence;

    /**
     * @param registry the store's, whose {@code buildEvent} hands back an event that is wrapped already
     * @param aggregate the aggregate of {@code events}, or null
     * @param events what the tag query selected, by sequence
     */
    public TaggedEventBoundary(Streams streams, EventRegistry registry, T aggregate, List<Event<?>> events) {
        this.streams = Objects.requireNonNull(streams, "streams");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.newStreamId = registry.streamIdGenerator();
        this.aggregate = aggregate;
        this.events = List.copyOf(events);
        // 0 when nothing matched, which still guards: an event that appears later has a higher sequence
        this.lastSeenSequence = this.events.stream().mapToLong(Event::sequence).max().orElse(0);
    }

    @Override public T aggregate() { return aggregate; }

    @Override public long lastSeenSequence() { return lastSeenSequence; }

    @Override public List<Event<?>> events() { return events; }

    @Override
    public void appendOne(Object event) {
        // Built first, whoever wrapped it: the tag members and the tag rules are applied there, and route it
        var built = registry.buildEvent(Objects.requireNonNull(event, "event"));
        var tags = built.tags();
        if (tags == null || tags.isEmpty()) {
            var inferred = EventTagInference.inferTags(built.data(), registry.tagTypes());
            if (inferred.isEmpty()) {
                throw new IllegalStateException("Cannot append '" + built.data().getClass().getSimpleName() + "' to a DCB boundary: it carries no "
                    + "tags and none could be inferred from its members. Set them explicitly with withTag(), or give the event a member of a "
                    + "registered tag type.");
            }
            inferred.forEach(built::addTag);
            tags = built.tags();
        }

        var target = TagStreamRouting.findStream(built.eventType(), tags, registry::findTagType, registry.streamIdentity());
        if (target == null) {
            // No tag names a stream, so the event gets one that nothing can conflict with
            streams.startStream(registry.streamIdentity() == StreamIdentity.AS_STRING ? UUID.randomUUID().toString() : newStreamId.get(), built);
            return;
        }
        var stream = streams.append(target.streamId(), built);
        // A stream the session has already may have been started as something more specific
        if (stream.aggregateType() == null && target.registration().aggregateType() != null) {
            stream.aggregateType(target.registration().aggregateType());
        }
    }

    @Override
    public void appendMany(Object... events) { appendMany(List.of(events)); }

    @Override
    public void appendMany(Iterable<?> events) {
        for (var event : Objects.requireNonNull(events, "events")) appendOne(event);
    }
}
