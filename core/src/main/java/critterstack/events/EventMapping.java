package critterstack.events;

import java.util.Objects;

/**
 * One registered event type: JasperFx's {@code IEventType} / {@code EventTypeData<T>}. Carries the alias written to the
 * {@code type} column and the class name written to {@code mt_dotnet_type}, and wraps data in an {@link Event} stamped
 * with both.
 */
public final class EventMapping<T> {
    private final Class<T> eventType;
    private volatile String eventTypeName;
    private volatile String javaTypeName;

    public EventMapping(Class<T> eventType, String eventTypeName) {
        this.eventType = Objects.requireNonNull(eventType, "eventType");
        this.eventTypeName = Objects.requireNonNull(eventTypeName, "eventTypeName");
        this.javaTypeName = eventType.getName();
    }

    /** The mapping JasperFx builds by default: the classic alias, or the {@link EventTypeName} annotation's. */
    public static <T> EventMapping<T> forType(Class<T> eventType) {
        var named = eventType.getAnnotation(EventTypeName.class);
        return new EventMapping<>(eventType, named != null ? named.value() : EventTypeNames.forType(eventType));
    }

    public Class<T> eventType() { return eventType; }

    public String eventTypeName() { return eventTypeName; }

    public void eventTypeName(String eventTypeName) { this.eventTypeName = Objects.requireNonNull(eventTypeName); }

    /** The alias: the same as {@link #eventTypeName()}. */
    public String alias() { return eventTypeName; }

    public String javaTypeName() { return javaTypeName; }

    public void javaTypeName(String javaTypeName) { this.javaTypeName = Objects.requireNonNull(javaTypeName); }

    /** Wrap data of this type in an event stamped with the alias and class name. */
    public Event<T> wrap(Object data) {
        return new Event<>(eventType.cast(data)).eventTypeName(eventTypeName).javaTypeName(javaTypeName);
    }
}
