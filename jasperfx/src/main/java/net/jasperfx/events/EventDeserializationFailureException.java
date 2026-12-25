package net.jasperfx.events;

import java.util.UUID;
import net.jasperfx.events.daemon.EventFailureContext;
import net.jasperfx.events.daemon.ShardFailureCategory;

/**
 * A stored event's body could not be read as its type. JasperFx's {@code EventDeserializationFailureException}:
 * raised while the row is read, before there is an event, so it knows the row's sequence and type name, and the
 * stream and tenant when the store read those columns first. The cause is the serializer's own failure; the
 * message never holds the body.
 */
public class EventDeserializationFailureException extends RuntimeException implements EventFailureContext {
    private final long sequence;
    private final String eventTypeName;
    private UUID streamId;
    private String streamKey;
    private String tenantId;

    public EventDeserializationFailureException(long sequence, String eventTypeName, Throwable cause) {
        this("Event deserialization error on sequence = " + sequence + " for event type " + eventTypeName, sequence, eventTypeName, cause);
    }

    protected EventDeserializationFailureException(String message, long sequence, String eventTypeName, Throwable cause) {
        super(message, cause);
        this.sequence = sequence;
        this.eventTypeName = eventTypeName;
    }

    /** The row's stream and tenant, for a store that read them before the body failed. Returns this. */
    public EventDeserializationFailureException stream(UUID streamId, String streamKey, String tenantId) {
        this.streamId = streamId;
        this.streamKey = streamKey == null || streamKey.isEmpty() ? null : streamKey;
        this.tenantId = tenantId;
        return this;
    }

    @Override public long sequence() { return sequence; }

    @Override public String eventTypeName() { return eventTypeName; }

    @Override public ShardFailureCategory category() { return ShardFailureCategory.EVENT_SERIALIZATION; }

    @Override public UUID streamId() { return streamId; }

    @Override public String streamKey() { return streamKey; }

    @Override public String tenantId() { return tenantId; }
}
