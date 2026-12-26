package net.jasperfx.events.upcasting;

/**
 * Turns the stored body of an old event into the event the application has now. JasperFx's
 * {@code IEventUpcaster}: the class form of an upcast, for one that needs more than a function.
 *
 * <p>{@link TypedEventUpcaster} reads the body as the old class first; {@link JsonEventUpcaster} reads the stored
 * JSON itself.
 */
public interface EventUpcaster {
    /** The stored event type name this upcaster takes, the name in the {@code type} column of the stored event. */
    String eventTypeName();

    /** The class of the event this upcaster returns. */
    Class<?> eventType();

    /** The event made of the stored body. */
    Object upcast(UpcastPayload payload);
}
