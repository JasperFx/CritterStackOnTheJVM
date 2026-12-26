package net.jasperfx.projections;

import java.util.List;
import net.jasperfx.events.EventEnvelope;

/**
 * A projection that reads what its events refer to before it applies them, once for a whole page. JasperFx's
 * {@code IEventEnrichment<TQuerySession>}, blocking.
 */
public interface EventEnrichment {
    void enrichEvents(ProjectionSession session, List<EventEnvelope<?>> events);
}
