package net.jasperfx.events;

import java.util.List;
import java.util.UUID;

/**
 * A writable handle to an event stream and its aggregate as they were when the stream was fetched: JasperFx's
 * {@code IEventStream<T>}. A session's {@code fetchForWriting} and {@code fetchForExclusiveWriting} return one.
 *
 * <p>Events appended to the handle are written when the session is saved, and the save fails with a
 * {@link net.jasperfx.ConcurrencyException} when the stream is no longer at {@link #startingVersion()}.
 *
 * <p>Not thread-safe, like the session it came from.
 *
 * @param <T> the aggregate type
 */
public interface EventStream<T> {
    /** The aggregate at the moment the stream was fetched, or null when the stream does not exist yet. */
    T aggregate();

    /** The version of the stream at the moment it was fetched, and 0 when the stream did not exist. */
    long startingVersion();

    /** The version the stream will have once the events on this handle are saved: the starting version plus their number. */
    long currentVersion();

    /** The stream's id, or null in a store whose streams are named by a string. JasperFx gives an empty Guid there. */
    UUID id();

    /** The stream's key, or null in a store whose streams are named by a {@code UUID}. */
    String key();

    /** The events appended to this stream in the session and not saved yet. */
    List<? extends EventEnvelope<?>> events();

    /** Append one event. */
    void appendOne(Object event);

    /** Append several events, in order. */
    void appendMany(Object... events);

    /** Append several events, in order. */
    void appendMany(Iterable<?> events);

    /** See {@link #alwaysEnforceConsistency(boolean)}. */
    boolean alwaysEnforceConsistency();

    /**
     * When true, the save checks that the stream is still at {@link #startingVersion()} even when no event was
     * appended to the handle: for a handler that decided to emit nothing and still needs the stream not to have
     * moved.
     */
    void alwaysEnforceConsistency(boolean value);

    /**
     * After a save, move the starting version on to the version the save wrote, so the handle can be used for
     * another unit of work. Does nothing while the handle's events are still waiting to be saved.
     */
    void tryFastForwardVersion();
}
