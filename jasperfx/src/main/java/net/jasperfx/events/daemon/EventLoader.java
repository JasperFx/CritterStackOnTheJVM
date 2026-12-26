package net.jasperfx.events.daemon;

import net.jasperfx.projections.EventPage;

/** Reads a page of events for a shard. JasperFx's {@code IEventLoader}, blocking. */
@FunctionalInterface
public interface EventLoader {
    EventPage load(EventRequest request);
}
