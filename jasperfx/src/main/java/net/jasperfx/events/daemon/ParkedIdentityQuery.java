package net.jasperfx.events.daemon;

/**
 * Which parked identities to list. A criterion that is null matches everything.
 *
 * @param limit the most rows to return; 100 by default
 */
public record ParkedIdentityQuery(String projectionName, Integer projectionVersion, String shardKey, String tenantId, int limit) {
    public static final int DEFAULT_LIMIT = 100;

    /** Every parked identity, up to the default limit. */
    public ParkedIdentityQuery() {
        this(null, null, null, null, DEFAULT_LIMIT);
    }

    public ParkedIdentityQuery withProjectionName(String projectionName) {
        return new ParkedIdentityQuery(projectionName, projectionVersion, shardKey, tenantId, limit);
    }

    public ParkedIdentityQuery withProjectionVersion(Integer projectionVersion) {
        return new ParkedIdentityQuery(projectionName, projectionVersion, shardKey, tenantId, limit);
    }

    public ParkedIdentityQuery withShardKey(String shardKey) {
        return new ParkedIdentityQuery(projectionName, projectionVersion, shardKey, tenantId, limit);
    }

    public ParkedIdentityQuery withTenantId(String tenantId) {
        return new ParkedIdentityQuery(projectionName, projectionVersion, shardKey, tenantId, limit);
    }

    public ParkedIdentityQuery withLimit(int limit) {
        return new ParkedIdentityQuery(projectionName, projectionVersion, shardKey, tenantId, limit);
    }
}
