package net.jasperfx.events.daemon;

import java.util.Objects;

/**
 * An operator's request to replay or discard parked identities of a projection: one identity by its text, the
 * oldest few, or all that match.
 */
public record ParkedActionRequest(
    String projectionName, ParkedAction action, Integer projectionVersion, String tenantId, String identityText, Integer oldest) {

    public ParkedActionRequest {
        Objects.requireNonNull(projectionName, "projectionName");
        Objects.requireNonNull(action, "action");
    }

    /** Every parked identity of the projection. */
    public ParkedActionRequest(String projectionName, ParkedAction action) {
        this(projectionName, action, null, null, null, null);
    }

    public ParkedActionRequest withProjectionVersion(Integer projectionVersion) {
        return new ParkedActionRequest(projectionName, action, projectionVersion, tenantId, identityText, oldest);
    }

    public ParkedActionRequest withTenantId(String tenantId) {
        return new ParkedActionRequest(projectionName, action, projectionVersion, tenantId, identityText, oldest);
    }

    public ParkedActionRequest withIdentityText(String identityText) {
        return new ParkedActionRequest(projectionName, action, projectionVersion, tenantId, identityText, oldest);
    }

    public ParkedActionRequest withOldest(Integer oldest) {
        return new ParkedActionRequest(projectionName, action, projectionVersion, tenantId, identityText, oldest);
    }
}
