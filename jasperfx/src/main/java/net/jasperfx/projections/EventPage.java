package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.daemon.UnreadableEvent;

/**
 * One page of events a loader read for a shard: the events above a floor, in sequence order, and the ceiling
 * the shard may record once it has processed them. JasperFx's {@code EventPage}, which is a list of events.
 */
public class EventPage extends ArrayList<EventEnvelope<?>> {
    private final long floor;
    private long ceiling;
    private long highWaterMark;
    private List<UnreadableEvent> unreadable;
    private Long lastObservedSequence;

    public EventPage(long floor) {
        this.floor = floor;
    }

    /** The exclusive floor of the page. */
    public long floor() { return floor; }

    /** The sequence the shard may record after this page, set by {@link #calculateCeiling}. */
    public long ceiling() { return ceiling; }

    public long highWaterMark() { return highWaterMark; }

    public EventPage highWaterMark(long highWaterMark) { this.highWaterMark = highWaterMark; return this; }

    /** The stored events the loader could not read and handed back for the shard to park. */
    public List<UnreadableEvent> unreadable() {
        return unreadable == null ? List.of() : Collections.unmodifiableList(unreadable);
    }

    public void addUnreadable(UnreadableEvent unreadable) {
        Objects.requireNonNull(unreadable, "unreadable");
        if (this.unreadable == null) this.unreadable = new ArrayList<>();
        this.unreadable.add(unreadable);
    }

    /**
     * The sequence of the last row the loader's query read, whether or not the row became an event, or null
     * when the loader does not say.
     */
    public Long lastObservedSequence() { return lastObservedSequence; }

    public EventPage lastObservedSequence(Long lastObservedSequence) { this.lastObservedSequence = lastObservedSequence; return this; }

    /** Sets the ceiling of a page none of whose rows were skipped. */
    public void calculateCeiling(int batchSize, long highWaterMark) {
        calculateCeiling(batchSize, highWaterMark, 0);
    }

    /**
     * Sets the ceiling. A page that did not fill the batch has read everything up to the high-water mark. A full
     * one stops at its last event; a full one whose every row was skipped stops at the last row the query read
     * when that is above the floor, and at the high-water mark otherwise.
     */
    public void calculateCeiling(int batchSize, long highWaterMark, int skippedEvents) {
        if (size() + skippedEvents != batchSize) {
            ceiling = highWaterMark;
            return;
        }

        if (!isEmpty()) {
            ceiling = get(size() - 1).sequence();
            return;
        }

        ceiling = lastObservedSequence != null && lastObservedSequence > floor ? lastObservedSequence : highWaterMark;
    }
}
