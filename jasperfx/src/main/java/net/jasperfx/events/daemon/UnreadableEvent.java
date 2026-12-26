package net.jasperfx.events.daemon;

import java.util.UUID;

/**
 * A stored event a loader could not turn into an event, kept on the page so the shard can park its stream.
 * JasperFx's {@code UnreadableEvent}.
 */
public record UnreadableEvent(
    long sequence, UUID streamId, String streamKey, String tenantId, String eventTypeName, Throwable exception) {
}
