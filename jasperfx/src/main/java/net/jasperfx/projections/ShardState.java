package net.jasperfx.projections;

import java.time.Instant;
import java.util.Objects;
import net.jasperfx.events.daemon.ShardAction;
import net.jasperfx.events.daemon.ShardFailure;

/**
 * The state of one projection shard, or of the high-water mark, at a point in time. JasperFx's
 * {@code ShardState}: what a running daemon publishes to its observers, and what a store reads from its
 * progression table.
 *
 * <p>Two states are equal when they name the same shard at the same sequence.
 */
public class ShardState {
    /** The name of the high-water mark's row in a store's progression table. */
    public static final String HIGH_WATER_MARK = "HighWaterMark";

    /** The name that stands for every projection where one name is asked for. */
    public static final String ALL_PROJECTIONS = "AllProjections";

    private final String shardName;
    private final long sequence;
    private final Instant timestamp;
    private String tenantId;
    private long rebuildThreshold;
    private ShardMode mode = ShardMode.CONTINUOUS;
    private int assignedNodeNumber;
    private ShardAction action = ShardAction.UPDATED;
    private Throwable exception;
    private long previousGoodMark;
    private Instant lastAdvanced;
    private Instant lastHeartbeat;
    private Instant lastUpdated;
    private String agentStatus;
    private String pauseReason;
    private ShardFailure failure;
    private Integer runningOnNode;
    private Long warningBehindThreshold;
    private Long criticalBehindThreshold;
    private Long skippedEventsCount;
    private Integer parkedCount;
    private String storeUri;
    private String databaseIdentifier;
    private boolean sideEffectsSuppressed;
    private Long sideEffectGateMark;

    /** The state of the shard with this identity at this sequence, recorded now. */
    public ShardState(String shardName, long sequence) {
        this.shardName = shardName;
        this.sequence = sequence;
        this.timestamp = Instant.now();
    }

    /** The state of a shard at this sequence, with the shard's tenant. */
    public ShardState(ShardName shardName, long sequence) {
        this(shardName.identity(), sequence);
        this.tenantId = shardName.tenantId();
    }

    /** The shard's identity, the text of its row in the progression table. */
    public String shardName() { return shardName; }

    /** The furthest sequence the shard has processed. */
    public long sequence() { return sequence; }

    /** When this state was recorded. */
    public Instant timestamp() { return timestamp; }

    /** The tenant partition the state belongs to, or null for store-global. */
    public String tenantId() { return tenantId; }

    public ShardState tenantId(String tenantId) { this.tenantId = tenantId; return this; }

    public long rebuildThreshold() { return rebuildThreshold; }

    public ShardState rebuildThreshold(long rebuildThreshold) { this.rebuildThreshold = rebuildThreshold; return this; }

    /** Whether the shard was running normally or rebuilding. {@link ShardMode#CONTINUOUS} unless set. */
    public ShardMode mode() { return mode; }

    public ShardState mode(ShardMode mode) { this.mode = mode; return this; }

    public int assignedNodeNumber() { return assignedNodeNumber; }

    public ShardState assignedNodeNumber(int assignedNodeNumber) { this.assignedNodeNumber = assignedNodeNumber; return this; }

    /** What the state reports. {@link ShardAction#UPDATED} unless set. */
    public ShardAction action() { return action; }

    public ShardState action(ShardAction action) { this.action = action; return this; }

    /** The exception that caused this state to be published, or null. For observers in this process. */
    public Throwable exception() { return exception; }

    public ShardState exception(Throwable exception) { this.exception = exception; return this; }

    /** The mark before a gap, on a state that reports the high-water mark skipping. */
    public long previousGoodMark() { return previousGoodMark; }

    public ShardState previousGoodMark(long previousGoodMark) { this.previousGoodMark = previousGoodMark; return this; }

    /** When the shard last advanced its position. */
    public Instant lastAdvanced() { return lastAdvanced; }

    public ShardState lastAdvanced(Instant lastAdvanced) { this.lastAdvanced = lastAdvanced; return this; }

    /**
     * The last heartbeat of the shard's agent. On a state published by a running daemon it beats while the agent
     * runs. On a state read from the progression table it stands still at the last lifecycle transition unless
     * the store writes the periodic beat, so it is no liveness signal there; {@link #lastUpdated()} is.
     */
    public Instant lastHeartbeat() { return lastHeartbeat; }

    public ShardState lastHeartbeat(Instant lastHeartbeat) { this.lastHeartbeat = lastHeartbeat; return this; }

    /**
     * When the shard's progression row was last written: whether the row is still maintained, not whether the
     * shard is advancing. Null on a state published live, and where a store cannot say.
     */
    public Instant lastUpdated() { return lastUpdated; }

    public ShardState lastUpdated(Instant lastUpdated) { this.lastUpdated = lastUpdated; return this; }

    /** The agent's status as text ("Running", "Paused", "Stopped"), or null. */
    public String agentStatus() { return agentStatus; }

    public ShardState agentStatus(String agentStatus) { this.agentStatus = agentStatus; return this; }

    /** Why the shard is paused, usually an exception's text. The detail of {@link #failure()} when there is one. */
    public String pauseReason() { return pauseReason; }

    public ShardState pauseReason(String pauseReason) { this.pauseReason = pauseReason; return this; }

    /** The classified reason the shard paused or stopped, or null on a state that reports no failure. */
    public ShardFailure failure() { return failure; }

    public ShardState failure(ShardFailure failure) { this.failure = failure; return this; }

    /** The node that is running the shard, or null. */
    public Integer runningOnNode() { return runningOnNode; }

    public ShardState runningOnNode(Integer runningOnNode) { this.runningOnNode = runningOnNode; return this; }

    /** How many events behind the shard may be before a health check warns; null is the default. */
    public Long warningBehindThreshold() { return warningBehindThreshold; }

    public ShardState warningBehindThreshold(Long value) { this.warningBehindThreshold = value; return this; }

    /** How many events behind the shard may be before a health check is critical; null is the default. */
    public Long criticalBehindThreshold() { return criticalBehindThreshold; }

    public ShardState criticalBehindThreshold(Long value) { this.criticalBehindThreshold = value; return this; }

    /** How many sequences the high-water agent stepped over; null when nothing reported it. */
    public Long skippedEventsCount() { return skippedEventsCount; }

    public ShardState skippedEventsCount(Long skippedEventsCount) { this.skippedEventsCount = skippedEventsCount; return this; }

    /** How many identities the shard holds parked; null when the shard does not park. */
    public Integer parkedCount() { return parkedCount; }

    public ShardState parkedCount(Integer parkedCount) { this.parkedCount = parkedCount; return this; }

    /** The URI of the event store the state belongs to, set by whoever publishes it, or null. */
    public String storeUri() { return storeUri; }

    public ShardState storeUri(String storeUri) { this.storeUri = storeUri; return this; }

    /** The identifier of the database the state came from, or null. */
    public String databaseIdentifier() { return databaseIdentifier; }

    public ShardState databaseIdentifier(String databaseIdentifier) { this.databaseIdentifier = databaseIdentifier; return this; }

    /**
     * True while the shard runs over events an earlier version of the projection already processed, with its
     * side effects held back until it reaches that version's mark.
     */
    public boolean sideEffectsSuppressed() { return sideEffectsSuppressed; }

    public ShardState sideEffectsSuppressed(boolean value) { this.sideEffectsSuppressed = value; return this; }

    /** The earlier version's mark the shard is catching up to while its side effects are held back, or null. */
    public Long sideEffectGateMark() { return sideEffectGateMark; }

    public ShardState sideEffectGateMark(Long sideEffectGateMark) { this.sideEffectGateMark = sideEffectGateMark; return this; }

    @Override
    public String toString() {
        return "ShardName: " + shardName + ", Sequence: " + sequence + ", Action: " + action.dotNetName();
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null || obj.getClass() != getClass()) return false;
        var other = (ShardState) obj;
        return Objects.equals(shardName, other.shardName) && sequence == other.sequence;
    }

    @Override
    public int hashCode() {
        return Objects.hash(shardName, sequence);
    }
}
