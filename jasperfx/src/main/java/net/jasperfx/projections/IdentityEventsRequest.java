package net.jasperfx.projections;

import java.util.Objects;

/**
 * A request for the events of one identity of a projection, as a tool or an operator asks for them. JasperFx's
 * {@code IdentityEventsRequest}.
 *
 * @param identity      the identity, as the projection has it or as its stored text
 * @param tenantId      null for the default tenant
 * @param afterSequence events after this sequence
 * @param ceiling       events up to this sequence; null for no bound
 * @param limit         the most events to return; 500 by default
 * @param scanWindow    how many events a scan may read, which a projection that can only scan requires
 */
public record IdentityEventsRequest(
    String projectionName, Object identity, String tenantId, long afterSequence, Long ceiling, int limit, Long scanWindow) {
    public static final int DEFAULT_LIMIT = 500;

    public IdentityEventsRequest {
        Objects.requireNonNull(projectionName, "projectionName");
        Objects.requireNonNull(identity, "identity");
    }

    public IdentityEventsRequest(String projectionName, Object identity) {
        this(projectionName, identity, null, 0, null, DEFAULT_LIMIT, null);
    }

    public IdentityEventsRequest withTenantId(String tenantId) {
        return new IdentityEventsRequest(projectionName, identity, tenantId, afterSequence, ceiling, limit, scanWindow);
    }

    public IdentityEventsRequest withAfterSequence(long afterSequence) {
        return new IdentityEventsRequest(projectionName, identity, tenantId, afterSequence, ceiling, limit, scanWindow);
    }

    public IdentityEventsRequest withCeiling(Long ceiling) {
        return new IdentityEventsRequest(projectionName, identity, tenantId, afterSequence, ceiling, limit, scanWindow);
    }

    public IdentityEventsRequest withLimit(int limit) {
        return new IdentityEventsRequest(projectionName, identity, tenantId, afterSequence, ceiling, limit, scanWindow);
    }

    public IdentityEventsRequest withScanWindow(Long scanWindow) {
        return new IdentityEventsRequest(projectionName, identity, tenantId, afterSequence, ceiling, limit, scanWindow);
    }
}
