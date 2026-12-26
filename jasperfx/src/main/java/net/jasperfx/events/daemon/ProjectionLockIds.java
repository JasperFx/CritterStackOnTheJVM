package net.jasperfx.events.daemon;

import java.util.Objects;
import net.jasperfx.projections.ShardName;

/**
 * The advisory lock id of a shard: JasperFx's {@code ProjectionLockIds.Compute}. Nodes that run the same shard
 * of the same schema must take the same lock, so the number is JasperFx's bit for bit: a .NET node and a JVM
 * node on one database then exclude each other.
 */
public final class ProjectionLockIds {
    private ProjectionLockIds() {
    }

    /**
     * The lock id for a shard.
     *
     * @param schemaQualifier what tells this store's shards from another store's in the same database: the
     *                        schema of its event tables
     * @param baseLockId      the store's daemon lock id ({@link DaemonSettings#daemonLockId()})
     * @throws ArithmeticException for the one hash in 2^32 that has no absolute value, where .NET throws
     *                             {@code OverflowException}
     */
    public static int compute(String schemaQualifier, ShardName shardName, int baseLockId) {
        Objects.requireNonNull(shardName, "shardName");
        return Math.absExact(deterministicHashCode(schemaQualifier + ":" + shardName.identity())) + baseLockId;
    }

    /**
     * JasperFx's {@code GetDeterministicHashCode}: a hash of a string's UTF-16 code units that is the same in
     * every process, which {@code String.hashCode} of .NET is not, and which is not {@code String.hashCode} of
     * Java either.
     */
    public static int deterministicHashCode(String value) {
        int hash1 = (5381 << 16) + 5381;
        int hash2 = hash1;

        for (int i = 0; i < value.length(); i += 2) {
            hash1 = ((hash1 << 5) + hash1) ^ value.charAt(i);
            if (i == value.length() - 1) break;
            hash2 = ((hash2 << 5) + hash2) ^ value.charAt(i + 1);
        }

        return hash1 + hash2 * 1566083941;
    }
}
