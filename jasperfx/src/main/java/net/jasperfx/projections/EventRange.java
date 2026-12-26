package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import net.jasperfx.events.CanWrapEvent;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.ProjectionDeleted;
import net.jasperfx.events.Updated;
import net.jasperfx.events.UpdatedEntity;
import net.jasperfx.events.daemon.ActionType;
import net.jasperfx.events.daemon.SubscriptionAgent;
import net.jasperfx.events.grouping.EventSlicer;
import net.jasperfx.events.grouping.NulloEventSlicer;

/**
 * One page of a shard's work: the events between two sequences, the groups a slicer made of them, and what the
 * projections did with them. JasperFx's {@code EventRange}.
 *
 * <p>Two ranges are equal when they are of the same shard, floor and ceiling.
 */
public class EventRange {
    private final ShardName shardName;
    private final long sequenceFloor;
    private final long sequenceCeiling;
    private final SubscriptionAgent agent;
    private BatchBehavior batchBehavior = BatchBehavior.INDIVIDUAL;
    private List<EventEnvelope<?>> events;
    private EventSlicer slicer = new NulloEventSlicer();
    private ProjectionBatch activeBatch;
    private final List<Object> groups = new ArrayList<>();
    private final List<CanWrapEvent> updates = new ArrayList<>();
    private List<AggregateCacheSource> upstream = new ArrayList<>();

    public EventRange(ShardName name, long floor, long ceiling, SubscriptionAgent agent) {
        this.shardName = name;
        this.sequenceFloor = floor;
        this.sequenceCeiling = ceiling;
        this.agent = agent;
    }

    public EventRange(SubscriptionAgent agent, long floor, long ceiling) {
        this(agent.name(), floor, ceiling, agent);
    }

    public EventRange(SubscriptionAgent agent, long ceiling) {
        this(agent.name(), 0, ceiling, agent);
    }

    public EventRange(ShardName shardName, long ceiling) {
        this(shardName, 0, ceiling, null);
    }

    /** Whether the range is written in a batch of its own or in the batch of a composite projection. */
    public BatchBehavior batchBehavior() { return batchBehavior; }

    public EventRange batchBehavior(BatchBehavior batchBehavior) {
        this.batchBehavior = Objects.requireNonNull(batchBehavior, "batchBehavior");
        return this;
    }

    /** The same range for one projection of a composite: its events, batch and upstream, under the leaf's name. */
    public EventRange cloneForExecutionLeaf(ShardName leafName) {
        var clone = new EventRange(leafName, sequenceFloor, sequenceCeiling, agent);
        clone.events = events;
        clone.batchBehavior = batchBehavior;
        clone.activeBatch = activeBatch;
        clone.upstream = upstream;
        return clone;
    }

    public ShardName shardName() { return shardName; }

    public long sequenceFloor() { return sequenceFloor; }

    public long sequenceCeiling() { return sequenceCeiling; }

    /** The events, or null before they are loaded. */
    public List<EventEnvelope<?>> events() { return events; }

    public EventRange events(List<EventEnvelope<?>> events) {
        this.events = events;
        return this;
    }

    /** The number of events, or the width of the range before they are loaded. */
    public int size() {
        return events != null ? events.size() : (int) (sequenceCeiling - sequenceFloor);
    }

    public SubscriptionAgent agent() { return agent; }

    /** The slicer the range was last sliced with; one that does not group until then. */
    public EventSlicer slicer() { return slicer; }

    /** The batch the range is written in while it is applied, or null. */
    public ProjectionBatch activeBatch() { return activeBatch; }

    public EventRange activeBatch(ProjectionBatch activeBatch) {
        this.activeBatch = activeBatch;
        return this;
    }

    /** Slices the events, replacing the groups of any earlier slicing. */
    public void slice(EventSlicer slicer) {
        var sliced = slicer.slice(this);
        groups.clear();
        groups.addAll(sliced);
        this.slicer = slicer;
    }

    /** The groups of the last slicing: a {@code SliceGroup} per tenant, or what the slicer made. */
    public List<Object> groups() { return Collections.unmodifiableList(groups); }

    /** Takes the event of a sequence out of the range, tells the agent, and slices again. */
    public void skipEventSequence(long eventSequence) {
        var remaining = new ArrayList<>(events);
        remaining.removeIf(event -> event.sequence() == eventSequence);
        events = remaining;
        agent.markSkipped(eventSequence);
        slice(slicer);
    }

    /** The documents stored while the range was applied, for the later stages of a composite projection. */
    public List<UpdatedEntity> updates() {
        var updated = new ArrayList<UpdatedEntity>();
        for (var update : updates) {
            if (update instanceof UpdatedEntity entity) updated.add(entity);
        }
        return updated;
    }

    /** Everything recorded while the range was applied: the documents stored and the ones deleted. */
    public List<CanWrapEvent> allRecordedActions() { return Collections.unmodifiableList(updates); }

    /**
     * Records what applying a slice did: its snapshot as an {@link Updated}, or a delete as a
     * {@link ProjectionDeleted}. A slice that did neither records nothing.
     *
     * @param documentType the slice's document type, which .NET takes from the type argument
     */
    public <S, ID> void markSliceAction(Class<S> documentType, String tenantId, EventSlice<S, ID> slice) {
        if (slice.snapshot() != null) {
            updates.add(new Updated<>(tenantId, slice.snapshot(), slice.resultingAction()));
        } else if (slice.resultingAction() == ActionType.DELETE || slice.resultingAction() == ActionType.HARD_DELETE) {
            updates.add(new ProjectionDeleted<>(documentType, slice.id(), tenantId));
        }
    }

    /** The earlier stages of a composite projection, whose caches the slices of this range may read. */
    public List<AggregateCacheSource> upstream() { return upstream; }

    public EventRange upstream(List<AggregateCacheSource> upstream) {
        this.upstream = Objects.requireNonNull(upstream, "upstream");
        return this;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (other == null || other.getClass() != getClass()) return false;
        var range = (EventRange) other;
        return Objects.equals(shardName, range.shardName) && sequenceFloor == range.sequenceFloor
            && sequenceCeiling == range.sequenceCeiling;
    }

    @Override
    public int hashCode() {
        var hashCode = shardName != null ? shardName.hashCode() : 0;
        hashCode = (hashCode * 397) ^ Long.hashCode(sequenceFloor);
        hashCode = (hashCode * 397) ^ Long.hashCode(sequenceCeiling);
        return hashCode;
    }

    @Override
    public String toString() {
        return "Event range of '" + shardName + "', " + sequenceFloor + " to " + sequenceCeiling;
    }
}
