package net.jasperfx.events.tags;

import java.util.List;
import net.jasperfx.events.EventEnvelope;

/**
 * What a session's {@code fetchForWritingByTags} returns: JasperFx's {@code IEventBoundary<T>}. The events a tag query
 * selects, whatever streams they are in, the aggregate they make, and a way to append what was decided from them.
 *
 * <p>When the session is saved with an event to append, the save fails with a
 * {@link net.jasperfx.events.DcbConcurrencyException} if anybody has appended an event with one of the query's tags
 * since the boundary was read. A save that appends nothing checks nothing.
 *
 * <p>Not thread-safe, like the session it came from.
 *
 * @param <T> the aggregate type
 */
public interface EventBoundary<T> {
    /** The aggregate of the selected events, or null when there were none. */
    T aggregate();

    /** The highest sequence among {@link #events()}, and 0 when there were none. */
    long lastSeenSequence();

    /** The selected events, by sequence. */
    List<? extends EventEnvelope<?>> events();

    /**
     * Append one event. Its tags are its own, or, when it has none, the members of its data that are of a registered
     * tag type. They say which stream it goes to ({@link TagStreamRouting}); one that no tag routes starts a stream of
     * its own.
     *
     * @throws IllegalStateException when the event has no tag and none can be inferred
     * @throws net.jasperfx.events.AmbiguousTagStreamException when several of its tags each name a stream
     */
    void appendOne(Object event);

    /** Append several events, in order, each as {@link #appendOne} does. */
    void appendMany(Object... events);

    /** Append several events, in order, each as {@link #appendOne} does. */
    void appendMany(Iterable<?> events);
}
