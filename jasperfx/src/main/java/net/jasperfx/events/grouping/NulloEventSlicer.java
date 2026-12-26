package net.jasperfx.events.grouping;

import java.util.List;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.projections.EventRange;

/** Does not group: the one group is the events themselves. JasperFx's {@code NulloEventSlicer}. */
public final class NulloEventSlicer implements EventSlicer {
    @Override
    public List<Object> slice(List<EventEnvelope<?>> events) {
        return List.of(events);
    }

    @Override
    public List<Object> slice(EventRange range) {
        return List.of(range.events());
    }
}
