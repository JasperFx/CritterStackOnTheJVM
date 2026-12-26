package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import net.jasperfx.events.ShardRole;
import org.junit.jupiter.api.Test;

/** Ported from EventTests/Projections/AsyncShardTests.cs (JasperFx v3.38.1). */
class AsyncShardTests {
    @Test
    void override_the_projection_name() {
        var options = new AsyncOptions();
        var filters = new EventFilterable();
        var shard = new AsyncShard(options, ShardRole.PROJECTION, new ShardName("Foo", "All", 3), null, filters);

        var overridden = shard.overrideProjectionName("Bar");

        assertEquals("Bar", overridden.name().name());
        assertEquals("All", overridden.name().shardKey());
        assertEquals(3, overridden.name().version());

        // JVM only: the rest of the shard is carried over
        assertSame(options, overridden.options());
        assertEquals(ShardRole.PROJECTION, overridden.role());
        assertSame(filters, overridden.filters());
    }

    @Test
    void override_the_projection_name_preserves_tenant_binding() {
        // a per-tenant shard carries its tenant on the name. Renaming it must keep the tenant, or every
        // tenant's shard collapses onto one store-global progress row.
        var shard = new AsyncShard(
            new AsyncOptions(), ShardRole.PROJECTION, ShardName.compose("Foo", ShardName.ALL, "tenant1", 3), null, new EventFilterable());

        var overridden = shard.overrideProjectionName("Bar");

        assertEquals("Bar", overridden.name().name());
        assertEquals("tenant1", overridden.name().tenantId());
        assertEquals("Bar:V3:All:tenant1", overridden.name().identity());
    }
}
