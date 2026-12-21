package critterstack.events;

/** A stored event names a type this process cannot load. JasperFx's {@code UnknownEventTypeException}. */
public class UnknownEventTypeException extends RuntimeException {
    private final String eventTypeName;

    public UnknownEventTypeException(String eventTypeName) {
        super("Unknown event type name '" + eventTypeName + "'. Register the type, or map the name to one with EventRegistry.mapEventType.");
        this.eventTypeName = eventTypeName;
    }

    public String eventTypeName() { return eventTypeName; }
}
