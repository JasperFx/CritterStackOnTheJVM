package net.jasperfx.events.daemon;

import java.util.UUID;
import net.jasperfx.events.EventEnvelope;

/**
 * A projection's own code failed on one event. JasperFx's {@code ApplyEventException}: it carries the event, and
 * the type being projected when the thrower knows it, so that the failure can be recorded against that event.
 *
 * <p>The message is composed when it is read, so a wrapper that learns the projected type later can still name
 * it. It names the event's type and the cause, and never the event's data.
 */
public class ApplyEventException extends RuntimeException implements EventFailureContext {
    private static final UUID EMPTY = new UUID(0L, 0L);

    private final transient EventEnvelope<?> event;
    private final String summary;
    private Class<?> projectedType;

    public ApplyEventException(EventEnvelope<?> event, Throwable cause) {
        this(event, cause, null);
    }

    public ApplyEventException(EventEnvelope<?> event, Throwable cause, Class<?> projectedType) {
        super(cause);
        this.event = event;
        this.summary = "Failure to apply event #" + event.sequence() + " Id(" + event.id() + ")";
        this.projectedType = projectedType;
    }

    /** The event the projection failed on. */
    public EventEnvelope<?> event() { return event; }

    /** The type being projected, or null when the thrower did not know it. */
    public Class<?> projectedType() { return projectedType; }

    /** Names the type being projected, for a wrapper that knows it where the thrower did not. Returns this. */
    public ApplyEventException projectedType(Class<?> projectedType) {
        this.projectedType = projectedType;
        return this;
    }

    @Override
    public String getMessage() {
        var text = new StringBuilder(summary);
        var eventType = eventTypeName(event);
        if (eventType != null) text.append(" (").append(eventType).append(')');
        if (projectedType != null) text.append(" to ").append(shortName(projectedType));
        var inner = getCause();
        if (inner != null) text.append(": ").append(shortName(inner.getClass())).append(": ").append(inner.getMessage());
        return text.toString();
    }

    private static String eventTypeName(EventEnvelope<?> event) {
        try {
            var type = event.eventType();
            if (type != null && type != Object.class) return shortName(type);
        } catch (RuntimeException e) {
            // an envelope that cannot say its type still has its stored name
        }
        var name = event.eventTypeName();
        return name == null || name.isEmpty() ? null : name;
    }

    // A nested class reads as Outer.Inner, as .NET's ShortNameInCode writes it.
    private static String shortName(Class<?> type) {
        var canonical = type.getCanonicalName();
        if (canonical == null) return type.getSimpleName();
        var pkg = type.getPackageName();
        return pkg.isEmpty() ? canonical : canonical.substring(pkg.length() + 1);
    }

    @Override public ShardFailureCategory category() { return ShardFailureCategory.APPLY_EVENT; }

    @Override public long sequence() { return event.sequence(); }

    @Override public String eventTypeName() { return event.eventTypeName(); }

    @Override public UUID eventId() { return event.id(); }

    @Override public UUID streamId() {
        var id = event.streamId();
        return id == null || EMPTY.equals(id) ? null : id;
    }

    @Override public String streamKey() {
        var key = event.streamKey();
        return key == null || key.isEmpty() ? null : key;
    }

    @Override public String tenantId() { return event.tenantId(); }

    @Override public Long version() { return event.version(); }
}
