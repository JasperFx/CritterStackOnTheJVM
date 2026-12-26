package net.jasperfx.events.daemon;

import net.jasperfx.projections.ShardName;

/**
 * A shard's progression row was not where the shard left it: another process is running the same shard.
 * JasperFx's {@code ProgressionProgressOutOfOrderException}.
 */
public class ProgressionProgressOutOfOrderException extends RuntimeException {
    private final String projectionName;
    private final long expectedFloor;
    private final long attemptedCeiling;

    public ProgressionProgressOutOfOrderException(ShardName progressionOrShardName) {
        super("Progression '" + progressionOrShardName
            + "' is out of order. This may happen when multiple processes try to process the projection");
        this.projectionName = null;
        this.expectedFloor = 0;
        this.attemptedCeiling = 0;
    }

    public ProgressionProgressOutOfOrderException(String projectionName, long expectedFloor, long ceiling) {
        super("Progression for '" + projectionName + "' is out of order. Expected floor " + expectedFloor
            + " but it had already moved. Attempted ceiling: " + ceiling + ".");
        this.projectionName = projectionName;
        this.expectedFloor = expectedFloor;
        this.attemptedCeiling = ceiling;
    }

    /** The shard's identity, or null when the exception was raised from a shard name alone. */
    public String projectionName() { return projectionName; }

    public long expectedFloor() { return expectedFloor; }

    public long attemptedCeiling() { return attemptedCeiling; }
}
