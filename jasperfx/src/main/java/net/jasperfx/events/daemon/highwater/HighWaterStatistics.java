package net.jasperfx.events.daemon.highwater;

import java.time.Duration;
import java.time.Instant;

/**
 * One reading of where a store's events are: the highest sequence assigned, the mark below which every event
 * is known to be committed, and the mark before it. JasperFx's {@code HighWaterStatistics}.
 */
public class HighWaterStatistics {
    private long lastMark;
    private long highestSequence;
    private long currentMark;
    private Instant lastUpdated;
    private long safeStartMark;
    private boolean includesSkipping;
    private Instant timestamp;
    private String tenantId;

    /** The mark the store had recorded before this reading. */
    public long lastMark() { return lastMark; }

    public HighWaterStatistics lastMark(long lastMark) { this.lastMark = lastMark; return this; }

    /** The highest sequence number the store has assigned. */
    public long highestSequence() { return highestSequence; }

    public HighWaterStatistics highestSequence(long highestSequence) { this.highestSequence = highestSequence; return this; }

    /** The mark this reading found: every event at or below it is committed. */
    public long currentMark() { return currentMark; }

    public HighWaterStatistics currentMark(long currentMark) { this.currentMark = currentMark; return this; }

    /** True when this reading's mark is above the one before it. */
    public boolean hasChanged() { return currentMark > lastMark; }

    /** When the recorded mark was last written, or null. */
    public Instant lastUpdated() { return lastUpdated; }

    public HighWaterStatistics lastUpdated(Instant lastUpdated) { this.lastUpdated = lastUpdated; return this; }

    /** The mark it is safe to start from when the detection looks only at the safe zone. */
    public long safeStartMark() { return safeStartMark; }

    public HighWaterStatistics safeStartMark(long safeStartMark) { this.safeStartMark = safeStartMark; return this; }

    /** Whether the mark stepped over a gap to get where it is. */
    public boolean includesSkipping() { return includesSkipping; }

    public HighWaterStatistics includesSkipping(boolean includesSkipping) { this.includesSkipping = includesSkipping; return this; }

    /** The database's time at the reading, or null when the detector did not set it. */
    public Instant timestamp() { return timestamp; }

    public HighWaterStatistics timestamp(Instant timestamp) { this.timestamp = timestamp; return this; }

    /** The tenant partition this reading is for, or null for store-global. */
    public String tenantId() { return tenantId; }

    public HighWaterStatistics tenantId(String tenantId) { this.tenantId = tenantId; return this; }

    /** What this reading says against the one before it. */
    public HighWaterStatus interpretStatus(HighWaterStatistics previous) {
        // An empty store: the sequence has been read once and nothing is stored
        if (highestSequence == 1 && currentMark == 0) return HighWaterStatus.CAUGHT_UP;
        if (currentMark == highestSequence) return HighWaterStatus.CAUGHT_UP;
        if (currentMark > previous.currentMark) return HighWaterStatus.CHANGED;
        return HighWaterStatus.STALE;
    }

    /**
     * How long ago the recorded mark was written, measured by the database's clock at this reading, or null when
     * the store has no time for it.
     */
    public Duration staleAge() {
        if (lastUpdated == null || timestamp == null) return null;
        return Duration.between(lastUpdated, timestamp);
    }
}
