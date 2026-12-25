package net.jasperfx.events;

import net.jasperfx.events.daemon.EventFailureContext;
import net.jasperfx.events.daemon.ShardFailureCategory;

/**
 * A stored event names a type this process has not registered. JasperFx's {@code UnknownEventTypeException}: its own
 * category of failure, apart from an event that cannot be deserialized, because the remedy is a registration and
 * not a fix to the data.
 */
public class UnknownEventTypeException extends RuntimeException implements EventFailureContext {
    /** The sequence of a failure raised where there was no row to read it from. */
    public static final long UNKNOWN_SEQUENCE = -1;

    private final String eventTypeName;
    private final long sequence;

    public UnknownEventTypeException(String eventTypeName) {
        this(eventTypeName, UNKNOWN_SEQUENCE);
    }

    public UnknownEventTypeException(String eventTypeName, long sequence) {
        this("Unknown event type name '" + eventTypeName + "'. Register the type with events.addEventType(type), or map the "
            + "name to one with events.mapEventType.", eventTypeName, sequence);
    }

    /**
     * A row whose type name no registered type has and whose stored class name, {@code storedTypeName}, this
     * process cannot load either: the message names both, since the class name says which application wrote it.
     */
    public UnknownEventTypeException(String eventTypeName, long sequence, String storedTypeName) {
        this("Unknown event type name '" + eventTypeName + "'" + (storedTypeName == null || storedTypeName.isEmpty()
            ? "" : ", stored for the class '" + storedTypeName + "', which this process cannot load")
            + ". Register the type with events.addEventType(type), or map the name to one with events.mapEventType.",
            eventTypeName, sequence);
    }

    protected UnknownEventTypeException(String message, String eventTypeName, long sequence) {
        super(message);
        this.eventTypeName = eventTypeName;
        this.sequence = sequence;
    }

    @Override public String eventTypeName() { return eventTypeName; }

    @Override public long sequence() { return sequence; }

    @Override public ShardFailureCategory category() { return ShardFailureCategory.UNKNOWN_EVENT_TYPE; }
}
