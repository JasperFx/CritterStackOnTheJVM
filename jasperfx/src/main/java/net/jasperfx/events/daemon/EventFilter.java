package net.jasperfx.events.daemon;

import java.util.Collection;

/** The events a shard reads. JasperFx's {@code IEventFilter}. */
public interface EventFilter {
    /** Whether the shard reads every event, whatever its type. */
    boolean matchesAnyEvent();

    /** The event types the shard reads when it does not read every event. */
    Collection<Class<?>> eventTypes();
}
