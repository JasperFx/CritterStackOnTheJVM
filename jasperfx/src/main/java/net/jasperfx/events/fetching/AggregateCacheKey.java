package net.jasperfx.events.fetching;

import java.util.Objects;

/**
 * Names one cached aggregate: JasperFx's {@code AggregateCacheKey}.
 *
 * <p>The database and the tenant are always part of the key, because leaving either out would hand one tenant's
 * aggregate to another. The parts compare by value, so the id is a {@code UUID}, a {@code String} or another type with
 * {@code equals}.
 *
 * @param aggregateType the aggregate's class
 * @param databaseIdentifier what the store calls the database the aggregate was read from
 * @param tenantId the tenant the stream belongs to, or {@link #GLOBAL_TENANT}
 * @param id the stream's id
 */
public record AggregateCacheKey(Class<?> aggregateType, String databaseIdentifier, String tenantId, Object id) {
    /** The tenant of an aggregate that belongs to none. */
    public static final String GLOBAL_TENANT = "*global*";

    public AggregateCacheKey {
        Objects.requireNonNull(aggregateType, "aggregateType");
        Objects.requireNonNull(databaseIdentifier, "databaseIdentifier");
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(id, "id");
    }
}
