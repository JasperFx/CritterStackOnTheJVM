package net.jasperfx.events.daemon;

import static org.junit.jupiter.api.Assertions.*;

import net.jasperfx.projections.ShardName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * JVM only. The hash is held to values computed on .NET 10 with JasperFx v3.38.1's
 * {@code GetDeterministicHashCode}: a JVM node and a .NET node must compute the same advisory lock id for a
 * shard, or both run it.
 */
class ProjectionLockIdsTests {
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "public:Trips:All|-1184986436",
        "public:Trips:V2:All|1979386424",
        "tenant_a:Trips:All:acme|-1664570973",
        "public:HighWaterMark|-1410354027",
        "a|-842352707",
        "ab|938310215",
        "schema:Ünïcödé:All|-1725620059",
        "marten:Orders:V3:All:tenant-with-a-long-name|1392265304"})
    void the_hash_is_the_one_dot_net_computes(String text, int expected) {
        assertEquals(expected, ProjectionLockIds.deterministicHashCode(text));
    }

    @Test
    void the_hash_of_the_empty_string() {
        assertEquals(757602046, ProjectionLockIds.deterministicHashCode(""));
    }

    @Test
    void the_lock_id_is_the_absolute_hash_of_schema_and_shard_identity_plus_the_base() {
        assertEquals(1184986436 + 4444, ProjectionLockIds.compute("public", new ShardName("Trips"), 4444));
        assertEquals(1979386424 + 4444, ProjectionLockIds.compute("public", new ShardName("Trips", ShardName.ALL, 2), 4444));
        assertEquals(1664570973, ProjectionLockIds.compute("tenant_a", ShardName.compose("Trips", ShardName.ALL, "acme"), 0));
    }

    @Test
    void two_schemas_take_different_locks_for_the_same_shard() {
        var shard = new ShardName("Trips");
        assertNotEquals(ProjectionLockIds.compute("one", shard, 4444), ProjectionLockIds.compute("two", shard, 4444));
    }
}
