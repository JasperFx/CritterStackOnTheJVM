package net.jasperfx.events;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What a projection's side effects are handed after a slice was applied: the snapshot, and the calls that raise
 * events and publish messages along with the projected document. JasperFx's {@code IEventSlice<T>}.
 *
 * @param <S> the projected document
 */
public interface AggregateEventSlice<S> extends EventSliceView {
    /** Appends an event to another stream, by its id. */
    void appendEvent(UUID streamId, Object event);

    /** Appends an event to another stream, by its key. */
    void appendEvent(String streamKey, Object event);

    /** Appends an event to the stream this slice's identity names. */
    void appendEvent(Object event);

    /** Publishes a message with the projected document's write. */
    void publishMessage(Object message);

    /** Publishes a message with metadata of its own. */
    void publishMessage(Object message, MessageMetadata metadata);

    /** The projected document after the slice's events, or null when it was deleted or never made. */
    S snapshot();

    /** The events raised so far. */
    List<Event<?>> raisedEvents();

    /** The messages published so far without metadata. */
    List<Object> publishedMessages();

    /** The messages published so far with metadata. */
    List<Map.Entry<Object, MessageMetadata>> publishedMessagesWithMetadata();
}
