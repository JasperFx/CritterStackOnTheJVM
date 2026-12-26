package net.jasperfx.events.grouping;

import java.util.List;
import net.jasperfx.events.EventEnvelope;

/**
 * Turns one event that holds a collection into that event followed by one event per element, so a projection
 * applies each element by itself. JasperFx's {@code IFanOutRule}.
 */
public interface FanOutRule {
    /** The type of the event data that is fanned out. */
    Class<?> originatingType();

    FanoutMode mode();

    /**
     * The events with the children added behind their parents. The list handed in is changed and returned when
     * it can be; otherwise a new list is returned.
     */
    List<EventEnvelope<?>> apply(List<EventEnvelope<?>> events);
}
