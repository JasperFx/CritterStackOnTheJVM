package net.jasperfx.projections;

import java.util.List;

/**
 * Something the daemon runs in shards: a projection or a subscription. JasperFx's {@code ISubscriptionSource}
 * with its generic twin, as data: what it is called, its version, and the shards it runs in. Building the
 * running execution of a shard, and the description a monitor reads, belong to the daemon.
 */
public interface SubscriptionSource {
    /** Replaces the version, for the code that reads one from an annotation. Does nothing unless overridden. */
    default void overwriteVersion(int version) {
    }

    /** The name in the daemon, the first part of each shard's name. */
    String name();

    /** The version of the definition. */
    int version();

    SubscriptionType type();

    ProjectionLifecycle lifecycle();

    /** The names of the shards this source runs in, with no tenant. */
    List<ShardName> shardNames();

    /** The class the application wrote, which a wrapper answers with what it wraps. */
    Class<?> implementationType();

    /** The shards this source runs in, each with its options and its event filter. */
    List<AsyncShard> shards();

    /** The options of this source's shards. */
    AsyncOptions options();
}
