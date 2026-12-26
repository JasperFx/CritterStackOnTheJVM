package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import net.jasperfx.events.ProjectionProgressRow;
import net.jasperfx.events.daemon.ShardAction;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * The facts about a shard's state and a progress row as data, which JasperFx v3.38.1 keeps in
 * EventTests/Daemon/ShardStateTrackerTests.cs and EventTests/Daemon/ReadProjectionProgressDefaultsTests.cs.
 * The rest of those classes run the tracker and the daemon and are the daemon nodes'.
 */
class ShardStateTests {
    // ShardStateTrackerTests

    @Test
    void default_state_action_is_update() {
        assertEquals(ShardAction.UPDATED, new ShardState("foo", 22L).action());
    }

    @Test
    void shard_state_skipped_events_count_defaults_to_null() {
        // null is "not reported", which a monitor shows differently from zero
        assertNull(new ShardState("foo", 100).skippedEventsCount());
    }

    @Test
    void shard_state_skipped_events_count_round_trips() {
        var state = new ShardState(ShardState.HIGH_WATER_MARK, 1_000_000).skippedEventsCount(42L);

        assertEquals(42L, state.skippedEventsCount());
    }

    @Test
    void shard_state_database_identifier_defaults_to_null() {
        assertNull(new ShardState("foo", 100).databaseIdentifier());
    }

    // ReadProjectionProgressDefaultsTests

    @Test
    void null_tenant_id_means_store_global_or_default_tenant() {
        assertNull(new ProjectionProgressRow("Orders", null, 1, "Running", null).tenantId());
    }

    @Test
    void null_agent_status_means_the_store_does_not_persist_one() {
        assertNull(new ProjectionProgressRow("Orders", null, 1, null, null).agentStatus());
    }

    @Test
    void last_updated_is_null_unless_a_store_sets_it() {
        var row = new ProjectionProgressRow("Orders", null, 1, "Running", null);
        assertNull(row.lastUpdated());

        var stamp = Instant.parse("2026-09-30T12:00:00Z");
        assertEquals(stamp, row.withLastUpdated(stamp).lastUpdated());
    }

    @Test
    void shard_state_last_updated_defaults_to_null() {
        assertNull(new ShardState("HighWaterMark", 10).lastUpdated());
    }

    /** JVM only: the text a monitor and a log show, and the names .NET stores. */
    @Test
    void the_text_forms_are_dot_nets() {
        assertEquals("ShardName: Trips:All, Sequence: 12, Action: Updated", new ShardState("Trips:All", 12).toString());
        assertEquals("continuous", ShardMode.CONTINUOUS.dotNetName());
        assertEquals("rebuilding", ShardMode.REBUILDING.dotNetName());
        assertEquals("Paused", net.jasperfx.AgentStatus.PAUSED.dotNetName());
        assertEquals("HighWaterMark", ShardState.HIGH_WATER_MARK);
    }

    /** JVM only: a state made for a shard carries the shard's tenant. */
    @Test
    void a_state_for_a_shard_name_takes_its_identity_and_tenant() {
        var state = new ShardState(ShardName.compose("Trips", ShardName.ALL, "acme"), 5);

        assertEquals("Trips:All:acme", state.shardName());
        assertEquals("acme", state.tenantId());
        assertEquals(ShardMode.CONTINUOUS, state.mode());
    }
}
