package net.jasperfx.events;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.ShardState;

/**
 * One database of an event store, as the projection and daemon model reads it. The JVM twin of JasperFx's
 * {@code IEventDatabase}, holding today the members the model in this module calls: a shard's progress, the
 * projection start floors and the event-range marks. The daemon's nodes add theirs (dead letters, parked
 * identities, extended progression, lag) as they are built.
 *
 * <p>Every call blocks, as every call of the store does. A member with a default that throws
 * {@link UnsupportedOperationException} is a seam a store may not have, as in JasperFx; the callers say what
 * that means for them.
 */
public interface EventDatabase {
    /** The name that tells this database from the store's others. Compared without regard to case. */
    String identifier();

    /** The database as a URI, which shard names carry. */
    URI databaseUri();

    /** The last sequence the shard recorded, 0 when it has no row. */
    long projectionProgressFor(ShardName name);

    /**
     * The sequence just below the first event at or after the time, or null when there is no event below that
     * time.
     */
    Long findEventStoreFloorAtTime(Instant timestamp);

    /** The highest sequence number assigned in this database. */
    long fetchHighestEventSequenceNumber();

    /** The progress of every shard that has a row. */
    List<ShardState> allProjectionProgress();

    /**
     * The stored start floor of a projection, or null when none is stored. A floor is the sequence below which
     * the projection has no history that matters: a continuous start begins at the higher of its progress and
     * the floor, and a rebuild replays from it. Keyed by the projection's name without its version, and the
     * tenant (null for store-global).
     */
    default Long fetchProjectionFloor(String projectionName, String tenantId) {
        throw new UnsupportedOperationException(getClass().getName()
            + " does not implement EventDatabase.fetchProjectionFloor, so it cannot persist a projection start floor.");
    }

    /**
     * Stores the floor only if none is stored yet, and returns the floor that is stored afterwards: the winner
     * of any race.
     */
    default long trySetProjectionFloor(String projectionName, String tenantId, long floor) {
        throw new UnsupportedOperationException(getClass().getName()
            + " does not implement EventDatabase.trySetProjectionFloor, so it cannot persist a projection start floor.");
    }

    /** Sets the floor whatever is stored, or clears it with null. Nothing is reprocessed by the call itself. */
    default void setProjectionFloor(String projectionName, String tenantId, Long floor) {
        throw new UnsupportedOperationException(getClass().getName()
            + " does not implement EventDatabase.setProjectionFloor, so it cannot persist a projection start floor.");
    }

    /**
     * The event-range mark stored under the key for the tenant (null for store-global), or null when none is
     * stored. The keys are {@link EventRangeMarks}'.
     */
    default Long fetchEventRangeMark(String key, String tenantId) {
        throw new UnsupportedOperationException(getClass().getName()
            + " does not implement EventDatabase.fetchEventRangeMark, so it cannot store event-range marks.");
    }

    /** Stores the mark only if none is stored yet, and returns the mark that is stored afterwards. */
    default long trySetEventRangeMark(String key, String tenantId, long mark) {
        throw new UnsupportedOperationException(getClass().getName()
            + " does not implement EventDatabase.trySetEventRangeMark, so it cannot store event-range marks.");
    }

    /** Sets the mark whatever is stored, or clears it with null. */
    default void setEventRangeMark(String key, String tenantId, Long mark) {
        throw new UnsupportedOperationException(getClass().getName()
            + " does not implement EventDatabase.setEventRangeMark, so it cannot store event-range marks.");
    }
}
