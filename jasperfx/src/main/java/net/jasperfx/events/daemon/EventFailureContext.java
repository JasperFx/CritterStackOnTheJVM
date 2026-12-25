package net.jasperfx.events.daemon;

import java.util.UUID;

/**
 * What a failure knows about the stored event it is about: JasperFx's {@code IEventFailureContext}. An exception
 * raised while a row is being read, before there is an event, knows its sequence and the type name stored in the
 * row, and may know nothing else: every other member may be null.
 */
public interface EventFailureContext {
    /** The category the failure declares for itself; nothing sniffs it from the exception's class name. */
    ShardFailureCategory category();

    /** The event's {@code seq_id}, or -1 where the place that raised the failure had no row. */
    long sequence();

    /** The type name stored with the event. */
    String eventTypeName();

    default UUID eventId() { return null; }

    default UUID streamId() { return null; }

    default String streamKey() { return null; }

    default String tenantId() { return null; }

    default Long version() { return null; }
}
