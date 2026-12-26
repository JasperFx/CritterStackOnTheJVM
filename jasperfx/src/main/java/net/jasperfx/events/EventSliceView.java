package net.jasperfx.events;

import java.util.List;

/** The events grouped for one projected document, and their tenant. JasperFx's {@code IEventSlice}. */
public interface EventSliceView {
    String tenantId();

    /** The slice's events, in the order they are applied. */
    List<EventEnvelope<?>> events();
}
