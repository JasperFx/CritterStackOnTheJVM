package net.jasperfx.events.daemon;

import java.util.UUID;
import net.jasperfx.events.EventEnvelope;

/**
 * The event a shard failed on, as a plain value that survives a hop to another process. JasperFx's
 * {@code EventFailureDetails}. It names the event and never holds its data.
 *
 * @param sequence      the event's sequence
 * @param eventTypeName the stored event type name, or null when it is not known
 * @param eventId       the event's id, or null
 * @param streamId      the stream's id on a store of Guid ids, or null
 * @param streamKey     the stream's key on a store of string keys, or null
 * @param tenantId      the event's tenant, or null
 * @param version       the event's version in its stream, or null
 */
public record EventFailureDetails(
    long sequence, String eventTypeName, UUID eventId, UUID streamId, String streamKey, String tenantId, Long version) {

    private static final UUID EMPTY = new UUID(0L, 0L);

    /** The details a failure declares about itself. */
    public static EventFailureDetails from(EventFailureContext context) {
        return new EventFailureDetails(context.sequence(), context.eventTypeName(), context.eventId(),
            context.streamId(), context.streamKey(), context.tenantId(), context.version());
    }

    /** The details of an event. The half of the stream identity the store does not use is null. */
    public static EventFailureDetails from(EventEnvelope<?> event) {
        var streamId = event.streamId();
        var streamKey = event.streamKey();
        return new EventFailureDetails(event.sequence(), event.eventTypeName(), event.id(),
            streamId == null || EMPTY.equals(streamId) ? null : streamId,
            streamKey == null || streamKey.isEmpty() ? null : streamKey,
            event.tenantId(), event.version());
    }

    @Override
    public String toString() {
        var stream = streamId != null ? streamId.toString() : streamKey;
        return "event #" + sequence
            + (eventTypeName == null ? "" : " (" + eventTypeName + ")")
            + (stream == null ? "" : " on stream " + stream)
            + (tenantId == null ? "" : " for tenant '" + tenantId + "'");
    }
}
