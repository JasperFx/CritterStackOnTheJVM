package net.jasperfx.events.daemon;

import java.time.Duration;

/** The daemon's settings as the running parts read them. JasperFx's {@code IReadOnlyDaemonSettings}. */
public interface ReadOnlyDaemonSettings {
    Duration staleSequenceThreshold();

    Duration slowPollingTime();

    Duration fastPollingTime();

    Duration healthCheckPollingTime();

    Duration highWaterStalenessThreshold();

    /** Null turns the stall detection off. */
    default Duration highWaterProgressStallThreshold() { return null; }

    /** Null keeps the periodic heartbeat out of the progression table. */
    Duration extendedProgressionHeartbeatInterval();

    default Duration shardHeartbeatInterval() { return DaemonSettings.DEFAULT_SHARD_HEARTBEAT_INTERVAL; }

    Duration stopAndDrainTimeout();

    int maxConcurrentSideEffectGateWarmupsPerDatabase();

    default boolean serializeTenantProjectionBatches() { return false; }

    default int tenantLoadBudget() { return 0; }

    default Double tenantLoadMemoryThreshold() { return 0.9; }

    DaemonMode asyncMode();
}
