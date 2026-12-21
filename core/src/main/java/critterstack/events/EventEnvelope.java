package critterstack.events;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An event with its metadata, as read: JasperFx's {@code IEvent<T>}. Projections receive it, and a conventional method
 * may take it (or its data alone, or the data plus the envelope). {@code EventEnvelope<?>} is the untyped
 * {@code IEvent}. {@link Event} is the implementation, and the one a store fills in while appending.
 *
 * <p>Absent values are {@code null} where .NET uses a default: a string-identified stream has a null
 * {@link #streamId()} (.NET: {@code Guid.Empty}), and an event not yet stamped has a null {@link #timestamp()}.</p>
 */
public interface EventEnvelope<T> {
    /** The event data. */
    T data();

    /** Unique identifier of the event. */
    UUID id();

    /** The event's position in its stream, from 1. */
    long version();

    /** The event's position in the whole event store. */
    long sequence();

    /** The stream's id when streams are identified by UUID, else null. */
    UUID streamId();

    /** The stream's key when streams are identified by string, else null. */
    String streamKey();

    /** When the event was captured. */
    Instant timestamp();

    /** The tenant; {@link StorageConstants#DEFAULT_TENANT_ID} when the store is not multi-tenanted. */
    String tenantId();

    /** The event data's class. */
    Class<?> eventType();

    /** The alias the event type is stored under: the {@code type} column. */
    String eventTypeName();

    /** The event data's JVM class name, as written to the {@code mt_dotnet_type} column. */
    String javaTypeName();

    String causationId();

    String correlationId();

    /** The user or process that captured the event, when the store records it. */
    String userName();

    /** User defined metadata; null until a header is set. */
    Map<String, Object> headers();

    /** One header, or null. */
    default Object header(String key) {
        var headers = headers();
        return headers == null ? null : headers.get(key);
    }

    /** DCB tags; null when none were set or read. */
    List<EventTag> tags();

    /** Whether the event's stream was archived. */
    boolean isArchived();

    /** Whether replays and subscriptions should skip the event. */
    boolean isSkipped();

    /** The stream's aggregate alias, when known (the async daemon fills it in). */
    String aggregateTypeName();

    /** A minimal envelope, for tests and hand-written projections. */
    static <T> EventEnvelope<T> of(T data, long version, long sequence, UUID streamId) {
        return Event.of(data).version(version).sequence(sequence).streamId(streamId).timestamp(Instant.EPOCH);
    }
}
