package net.jasperfx.events;

import java.util.Map;

/**
 * What a session contributes to the metadata of the events it appends: JasperFx's {@code IMetadataContext}.
 * {@link StreamAction#prepareEvents} copies each enabled value onto every event that does not already carry one.
 */
public interface MetadataContext {
    String tenantId();

    default String causationId() { return null; }

    default String correlationId() { return null; }

    default String currentUserName() { return null; }

    default Map<String, Object> headers() { return null; }

    default boolean causationIdEnabled() { return false; }

    default boolean correlationIdEnabled() { return false; }

    default boolean headersEnabled() { return false; }

    default boolean userNameEnabled() { return false; }
}
