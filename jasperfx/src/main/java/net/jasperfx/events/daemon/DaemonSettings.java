package net.jasperfx.events.daemon;

import java.time.Duration;
import java.util.function.Function;
import net.jasperfx.events.EventDatabase;
import net.jasperfx.events.daemon.highwater.DaemonWakeup;

/**
 * The settings of the asynchronous daemon. JasperFx's {@code DaemonSettings}, with its names (in Java's casing)
 * and its defaults; Marten 10 changes none of them.
 *
 * <p>These are settings and nothing else: no part of the daemon runs from this module. Not carried over:
 * {@code ActivitySource} (this module has no telemetry dependency) and the obsolete
 * {@code SideEffectGateTimeout}, which JasperFx no longer reads.
 */
public class DaemonSettings implements ReadOnlyDaemonSettings {
    /** The batch size of a rebuild. */
    public static final int REBUILD_BATCH_SIZE = 1000;

    /** How often a running shard's agent beats, unless set. */
    public static final Duration DEFAULT_SHARD_HEARTBEAT_INTERVAL = Duration.ofSeconds(10);

    /**
     * The window within which a progression row counts as maintained by a running shard, JasperFx's
     * {@code IdentityRebuildGuard.DefaultLiveWindow}.
     */
    public static final Duration DEFAULT_LIVE_WINDOW = Duration.ofSeconds(30);

    /** The longest heartbeat interval a shard may be given: a third of {@link #DEFAULT_LIVE_WINDOW}. */
    public static final Duration MAXIMUM_SHARD_HEARTBEAT_INTERVAL = DEFAULT_LIVE_WINDOW.dividedBy(3);

    private String otelPrefix;
    private int daemonLockId = 4444;
    private int leadershipPollingTime = 5000;
    private Duration staleSequenceThreshold = Duration.ofSeconds(3);
    private Duration slowPollingTime = Duration.ofSeconds(1);
    private Duration extendedProgressionHeartbeatInterval;
    private Duration shardHeartbeatInterval = DEFAULT_SHARD_HEARTBEAT_INTERVAL;
    private Duration fastPollingTime = Duration.ofMillis(250);
    private Duration healthCheckPollingTime = Duration.ofSeconds(5);
    private Duration highWaterStalenessThreshold = Duration.ofSeconds(30);
    private Duration highWaterProgressStallThreshold = Duration.ofMinutes(2);
    private Duration agentPauseTime = Duration.ofSeconds(1);
    private Duration stopAndDrainTimeout = Duration.ofSeconds(5);
    private int maxConcurrentSideEffectGateWarmupsPerDatabase;
    private DaemonMode asyncMode = DaemonMode.DISABLED;
    private DaemonWakeup wakeup;
    private Function<EventDatabase, DaemonWakeup> wakeupFactory;
    private int maxConcurrentEventLoadsPerDatabase = 4;
    private int maxConcurrentBatchWritesPerDatabase = 4;
    private boolean serializeTenantProjectionBatches;
    private int tenantLoadBudget;
    private Double tenantLoadMemoryThreshold = 0.9;
    private Integer maxConcurrentRebuildsPerDatabase;

    public DaemonSettings() {
    }

    /** With the prefix the store's metrics and traces are named by. */
    public DaemonSettings(String otelPrefix) {
        this.otelPrefix = otelPrefix;
    }

    /** The prefix of the daemon's metric and trace names. */
    public String otelPrefix() { return otelPrefix; }

    public DaemonSettings otelPrefix(String otelPrefix) { this.otelPrefix = otelPrefix; return this; }

    /** The advisory lock id a hot-cold daemon takes to become the running one. 4444 by default. */
    public int daemonLockId() { return daemonLockId; }

    public DaemonSettings daemonLockId(int daemonLockId) { this.daemonLockId = daemonLockId; return this; }

    /** How often, in milliseconds, a node that does not hold the lock tries to take it. 5,000 by default. */
    public int leadershipPollingTime() { return leadershipPollingTime; }

    public DaemonSettings leadershipPollingTime(int milliseconds) { this.leadershipPollingTime = milliseconds; return this; }

    /**
     * How long the high-water mark waits on a gap in the sequence before it treats the missing numbers as never
     * coming. 3 seconds by default.
     */
    @Override public Duration staleSequenceThreshold() { return staleSequenceThreshold; }

    public DaemonSettings staleSequenceThreshold(Duration value) { this.staleSequenceThreshold = value; return this; }

    /** The polling interval when nothing is arriving. 1 second by default. */
    @Override public Duration slowPollingTime() { return slowPollingTime; }

    public DaemonSettings slowPollingTime(Duration value) { this.slowPollingTime = value; return this; }

    /**
     * How often a running shard's periodic heartbeat is written to the progression table. Null, the default,
     * writes the table at lifecycle transitions only.
     */
    @Override public Duration extendedProgressionHeartbeatInterval() { return extendedProgressionHeartbeatInterval; }

    public DaemonSettings extendedProgressionHeartbeatInterval(Duration value) {
        this.extendedProgressionHeartbeatInterval = value;
        return this;
    }

    /** How often a running shard's agent beats. 10 seconds by default. */
    @Override public Duration shardHeartbeatInterval() { return shardHeartbeatInterval; }

    /**
     * Sets the heartbeat interval.
     *
     * @throws IllegalArgumentException when the interval is not positive, or longer than
     *                                  {@link #MAXIMUM_SHARD_HEARTBEAT_INTERVAL}
     */
    public DaemonSettings shardHeartbeatInterval(Duration value) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException("The shard heartbeat interval must be positive.");
        }
        if (value.compareTo(MAXIMUM_SHARD_HEARTBEAT_INTERVAL) > 0) {
            throw new IllegalArgumentException("The shard heartbeat interval can be at most "
                + MAXIMUM_SHARD_HEARTBEAT_INTERVAL + ", a third of the live window (" + DEFAULT_LIVE_WINDOW
                + "), or a running shard could look stopped.");
        }
        this.shardHeartbeatInterval = value;
        return this;
    }

    /** The polling interval while events are arriving. 250 milliseconds by default. */
    @Override public Duration fastPollingTime() { return fastPollingTime; }

    public DaemonSettings fastPollingTime(Duration value) { this.fastPollingTime = value; return this; }

    /** How often the high-water agent is checked for being alive. 5 seconds by default. */
    @Override public Duration healthCheckPollingTime() { return healthCheckPollingTime; }

    public DaemonSettings healthCheckPollingTime(Duration value) { this.healthCheckPollingTime = value; return this; }

    /** How long without a high-water reading before the agent counts as stale. 30 seconds by default. */
    @Override public Duration highWaterStalenessThreshold() { return highWaterStalenessThreshold; }

    public DaemonSettings highWaterStalenessThreshold(Duration value) { this.highWaterStalenessThreshold = value; return this; }

    /**
     * How long the mark may stand still behind the sequence before the agent counts as stalled. 2 minutes by
     * default; null turns the detection off.
     */
    @Override public Duration highWaterProgressStallThreshold() { return highWaterProgressStallThreshold; }

    public DaemonSettings highWaterProgressStallThreshold(Duration value) {
        this.highWaterProgressStallThreshold = value;
        return this;
    }

    /** How long a paused agent waits before it tries again. 1 second by default. */
    public Duration agentPauseTime() { return agentPauseTime; }

    public DaemonSettings agentPauseTime(Duration value) { this.agentPauseTime = value; return this; }

    /** How long a stopping shard is given to finish what it has in flight. 5 seconds by default. */
    @Override public Duration stopAndDrainTimeout() { return stopAndDrainTimeout; }

    public DaemonSettings stopAndDrainTimeout(Duration value) { this.stopAndDrainTimeout = value; return this; }

    /** How many side-effect gate warm-ups run at once against one database. 0, the default, is no limit. */
    @Override public int maxConcurrentSideEffectGateWarmupsPerDatabase() { return maxConcurrentSideEffectGateWarmupsPerDatabase; }

    public DaemonSettings maxConcurrentSideEffectGateWarmupsPerDatabase(int value) {
        this.maxConcurrentSideEffectGateWarmupsPerDatabase = value;
        return this;
    }

    /** How the daemon is hosted. {@link DaemonMode#DISABLED} by default. */
    @Override public DaemonMode asyncMode() { return asyncMode; }

    public DaemonSettings asyncMode(DaemonMode value) { this.asyncMode = value; return this; }

    /** What the high-water agent waits on between polls; null is a plain wait. */
    public DaemonWakeup wakeup() { return wakeup; }

    public DaemonSettings wakeup(DaemonWakeup value) { this.wakeup = value; return this; }

    /** Builds a {@link DaemonWakeup} per database; wins over {@link #wakeup()} where it answers one. */
    public Function<EventDatabase, DaemonWakeup> wakeupFactory() { return wakeupFactory; }

    public DaemonSettings wakeupFactory(Function<EventDatabase, DaemonWakeup> value) { this.wakeupFactory = value; return this; }

    /** How many shards load events from one database at once. 4 by default. */
    public int maxConcurrentEventLoadsPerDatabase() { return maxConcurrentEventLoadsPerDatabase; }

    public DaemonSettings maxConcurrentEventLoadsPerDatabase(int value) { this.maxConcurrentEventLoadsPerDatabase = value; return this; }

    /** How many shards write a batch to one database at once. 4 by default. */
    public int maxConcurrentBatchWritesPerDatabase() { return maxConcurrentBatchWritesPerDatabase; }

    public DaemonSettings maxConcurrentBatchWritesPerDatabase(int value) { this.maxConcurrentBatchWritesPerDatabase = value; return this; }

    /** Whether the batches of one tenant's shards are written one after another. False by default. */
    @Override public boolean serializeTenantProjectionBatches() { return serializeTenantProjectionBatches; }

    public DaemonSettings serializeTenantProjectionBatches(boolean value) { this.serializeTenantProjectionBatches = value; return this; }

    /** The events one tenant may have loaded and waiting at once. 0, the default, is no budget. */
    @Override public int tenantLoadBudget() { return tenantLoadBudget; }

    public DaemonSettings tenantLoadBudget(int value) { this.tenantLoadBudget = value; return this; }

    /** The share of the memory limit at which tenant loads are held back. 0.9 by default; null turns it off. */
    @Override public Double tenantLoadMemoryThreshold() { return tenantLoadMemoryThreshold; }

    public DaemonSettings tenantLoadMemoryThreshold(Double value) { this.tenantLoadMemoryThreshold = value; return this; }

    /** How many rebuilds run at once against one database. Null, the default, is no limit of its own. */
    public Integer maxConcurrentRebuildsPerDatabase() { return maxConcurrentRebuildsPerDatabase; }

    public DaemonSettings maxConcurrentRebuildsPerDatabase(Integer value) { this.maxConcurrentRebuildsPerDatabase = value; return this; }
}
