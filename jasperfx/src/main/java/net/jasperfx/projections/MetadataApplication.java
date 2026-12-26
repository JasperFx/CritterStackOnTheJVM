package net.jasperfx.projections;

import net.jasperfx.events.EventEnvelope;

/** Copies metadata of the last event applied onto a projected document. JasperFx's {@code IMetadataApplication}. */
public interface MetadataApplication {
    Object applyMetadata(Object aggregate, EventEnvelope<?> lastEvent);
}
