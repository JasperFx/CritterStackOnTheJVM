package net.jasperfx.events.grouping;

import java.util.List;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.projections.EventRange;

/**
 * Cuts a page of events into the groups a projection's runner applies: one {@link SliceGroup} per tenant for an
 * aggregation, or the events as they are for a projection that does not group. JasperFx's {@code IEventSlicer}.
 */
public interface EventSlicer {
    /** The groups of some events. */
    List<Object> slice(List<EventEnvelope<?>> events);

    /** The groups of a range's events, each handed the range's upstream caches. */
    List<Object> slice(EventRange range);
}
