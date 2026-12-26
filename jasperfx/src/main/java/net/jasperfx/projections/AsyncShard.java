package net.jasperfx.projections;

import java.util.Objects;
import net.jasperfx.events.ShardRole;

/**
 * One shard of the asynchronous daemon as it is registered. JasperFx's {@code AsyncShard}.
 *
 * @param options the options of the shard
 * @param role whether the shard is a projection or a subscription
 * @param name the shard's name
 * @param source what the shard runs; the daemon builds the running execution from it, where JasperFx's record
 *               carries the factory
 * @param filters which events the shard reads
 */
public record AsyncShard(AsyncOptions options, ShardRole role, ShardName name, SubscriptionSource source, EventFilterable filters) {
    public AsyncShard {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(filters, "filters");
    }

    /** The same shard under another projection name, keeping its key, its tenant and its version. */
    public AsyncShard overrideProjectionName(String projectionName) {
        return new AsyncShard(
            options, role, ShardName.compose(projectionName, name.shardKey(), name.tenantId(), name.version()), source, filters);
    }
}
