package net.jasperfx.events.daemon;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The facts about a setting's default or its validation that JasperFx v3.38.1 keeps in the test classes of the
 * running daemon. Each test keeps its C# name and says which C# class it is from; the rest of those classes run
 * agents and are the daemon nodes'.
 */
class DaemonSettingsDefaultsTests {
    /** Daemon/BatchWriteGovernorDefaultsTests.cs. */
    @Test
    void daemon_settings_default_is_four() {
        assertEquals(4, new DaemonSettings().maxConcurrentBatchWritesPerDatabase());
        // Daemon/ThrottledEventLoaderTests.cs has a fact of the same name for the event loads
        assertEquals(4, new DaemonSettings().maxConcurrentEventLoadsPerDatabase());
    }

    /** Daemon/RebuildCapDefaultsTests.cs. */
    @Test
    void daemon_settings_default_is_null_meaning_store_derived() {
        assertNull(new DaemonSettings().maxConcurrentRebuildsPerDatabase());
    }

    /** Daemon/StopAndDrainTimeoutTests.cs. */
    @Test
    void the_default_is_still_five_seconds() {
        assertEquals(Duration.ofSeconds(5), new DaemonSettings().stopAndDrainTimeout());
    }

    /** Daemon/HighWater/HighWaterAgent_progress_stall_Tests.cs. */
    @Test
    void the_check_is_on_by_default() {
        assertEquals(Duration.ofMinutes(2), new DaemonSettings().highWaterProgressStallThreshold());
    }

    // Daemon/ShardHeartbeatIntervalTests.cs

    @Test
    void the_default_is_ten_seconds() {
        assertEquals(Duration.ofSeconds(10), new DaemonSettings().shardHeartbeatInterval());
        assertEquals(Duration.ofSeconds(10), DaemonSettings.DEFAULT_SHARD_HEARTBEAT_INTERVAL);
    }

    @Test
    void a_short_interval_is_accepted() {
        var settings = new DaemonSettings().shardHeartbeatInterval(Duration.ofMillis(500));
        assertEquals(Duration.ofMillis(500), settings.shardHeartbeatInterval());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void zero_and_negative_intervals_are_refused(int milliseconds) {
        var settings = new DaemonSettings();

        assertThrows(IllegalArgumentException.class, () -> settings.shardHeartbeatInterval(Duration.ofMillis(milliseconds)));

        assertEquals(DaemonSettings.DEFAULT_SHARD_HEARTBEAT_INTERVAL, settings.shardHeartbeatInterval());
    }

    @Test
    void the_live_window_stays_at_least_three_beats_above_the_longest_interval() {
        assertEquals(Duration.ofSeconds(10), DaemonSettings.MAXIMUM_SHARD_HEARTBEAT_INTERVAL);
        assertTrue(DaemonSettings.DEFAULT_LIVE_WINDOW.toNanos() / DaemonSettings.MAXIMUM_SHARD_HEARTBEAT_INTERVAL.toNanos() >= 3);

        var settings = new DaemonSettings().shardHeartbeatInterval(DaemonSettings.MAXIMUM_SHARD_HEARTBEAT_INTERVAL);
        assertEquals(Duration.ofSeconds(10), settings.shardHeartbeatInterval());

        // any longer and a running shard could go a whole live window without a beat and look stopped
        assertThrows(IllegalArgumentException.class,
            () -> settings.shardHeartbeatInterval(DaemonSettings.MAXIMUM_SHARD_HEARTBEAT_INTERVAL.plusNanos(100)));
    }

    /** JVM only: Marten's defaults, which the settings keep. */
    @Test
    void the_other_defaults_are_jasperfxs() {
        var settings = new DaemonSettings();

        assertEquals(4444, settings.daemonLockId());
        assertEquals(5000, settings.leadershipPollingTime());
        assertEquals(Duration.ofSeconds(3), settings.staleSequenceThreshold());
        assertEquals(Duration.ofSeconds(1), settings.slowPollingTime());
        assertEquals(Duration.ofMillis(250), settings.fastPollingTime());
        assertEquals(Duration.ofSeconds(5), settings.healthCheckPollingTime());
        assertEquals(Duration.ofSeconds(30), settings.highWaterStalenessThreshold());
        assertEquals(Duration.ofSeconds(1), settings.agentPauseTime());
        assertEquals(DaemonMode.DISABLED, settings.asyncMode());
        assertNull(settings.extendedProgressionHeartbeatInterval());
        assertNull(settings.wakeup());
        assertFalse(settings.serializeTenantProjectionBatches());
        assertEquals(1000, DaemonSettings.REBUILD_BATCH_SIZE);
    }

    // Daemon/Parking/parked_identity_contracts.cs: the two facts about the options

    @Test
    void the_defaults_do_not_park() {
        var options = new ErrorHandlingOptions();

        assertEquals(ProjectionErrorAction.PAUSE, options.applyErrors());
        assertEquals(ProjectionErrorAction.PAUSE, options.serializationErrors());
        assertEquals(1000, options.maxParkedIdentitiesPerShard());
        assertEquals(20, options.parkedTripMinimum());
        assertEquals(0.5, options.parkedTripFraction());
        assertEquals(10, options.parkedReplayBatchSize());
    }

    @Test
    void the_skip_flags_map_onto_the_actions_both_ways() {
        var options = new ErrorHandlingOptions().skipApplyErrors(true).skipSerializationErrors(true);

        assertEquals(ProjectionErrorAction.SKIP, options.applyErrors());
        assertEquals(ProjectionErrorAction.SKIP, options.serializationErrors());

        options.skipApplyErrors(false);
        assertEquals(ProjectionErrorAction.PAUSE, options.applyErrors());

        options.applyErrors(ProjectionErrorAction.PARK);
        assertFalse(options.skipApplyErrors());

        options.serializationErrors(ProjectionErrorAction.SKIP);
        assertTrue(options.skipSerializationErrors());
    }

    /** JVM only: JasperFx's defaults for a continuous run, which a projection graph starts from. */
    @Test
    void continuous_runs_skip_by_default() {
        var options = ErrorHandlingOptions.forContinuousRuns();

        assertEquals(ProjectionErrorAction.SKIP, options.applyErrors());
        assertEquals(ProjectionErrorAction.SKIP, options.serializationErrors());
        assertTrue(options.skipUnknownEvents());
    }

    // SharedExceptionTests.cs: the two facts about the progression exception

    @Test
    void progression_out_of_order_preserves_the_shardname_ctor() {
        var ex = new ProgressionProgressOutOfOrderException(new net.jasperfx.projections.ShardName("Trip", "All", 1));

        assertTrue(ex.getMessage().contains("out of order"));
        assertNull(ex.projectionName());
        assertEquals(0, ex.expectedFloor());
        assertEquals(0, ex.attemptedCeiling());
    }

    @Test
    void progression_out_of_order_folds_in_the_three_arg_ctor() {
        var ex = new ProgressionProgressOutOfOrderException("Trip", 100, 150);

        assertEquals("Trip", ex.projectionName());
        assertEquals(100, ex.expectedFloor());
        assertEquals(150, ex.attemptedCeiling());
        assertTrue(ex.getMessage().contains("Trip"));
        assertTrue(ex.getMessage().contains("100"));
        assertTrue(ex.getMessage().contains("150"));
    }
}
