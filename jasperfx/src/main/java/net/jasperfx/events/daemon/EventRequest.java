package net.jasperfx.events.daemon;

import java.util.Objects;
import net.jasperfx.projections.ShardName;

/**
 * What a shard asks an event loader for: the events above a floor, up to the high-water mark, a batch at a
 * time. JasperFx's {@code EventRequest}, without the handles to the running daemon (its runtime and metrics),
 * which the daemon adds when it is built.
 */
public final class EventRequest {
    private long floor;
    private long highWater;
    private int batchSize;
    private ShardName name;
    private ErrorHandlingOptions errorOptions;
    private boolean parksUnreadableEvents;

    /** The exclusive floor: the last sequence the shard has. */
    public long floor() { return floor; }

    public EventRequest floor(long floor) { this.floor = floor; return this; }

    /** The high-water mark the load may reach. */
    public long highWater() { return highWater; }

    public EventRequest highWater(long highWater) { this.highWater = highWater; return this; }

    /** The most events one page holds. */
    public int batchSize() { return batchSize; }

    public EventRequest batchSize(int batchSize) { this.batchSize = batchSize; return this; }

    /** The shard asking. */
    public ShardName name() { return name; }

    public EventRequest name(ShardName name) { this.name = name; return this; }

    /** What the loader does with an event it cannot read or does not know. */
    public ErrorHandlingOptions errorOptions() { return errorOptions; }

    public EventRequest errorOptions(ErrorHandlingOptions errorOptions) { this.errorOptions = errorOptions; return this; }

    /** Whether an unreadable event is handed back on the page for the shard to park, in place of failing the load. */
    public boolean parksUnreadableEvents() { return parksUnreadableEvents; }

    public EventRequest parksUnreadableEvents(boolean value) { this.parksUnreadableEvents = value; return this; }

    @Override
    public String toString() {
        return "Floor: " + floor + ", HighWater: " + highWater + ", BatchSize: " + batchSize;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) return true;
        if (obj == null || obj.getClass() != getClass()) return false;
        var other = (EventRequest) obj;
        return floor == other.floor && highWater == other.highWater && batchSize == other.batchSize;
    }

    @Override
    public int hashCode() {
        return Objects.hash(floor, highWater, batchSize);
    }
}
