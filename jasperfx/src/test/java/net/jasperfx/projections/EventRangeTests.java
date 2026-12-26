package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.LetterEvents.User;
import net.jasperfx.events.MessageMetadata;
import net.jasperfx.events.ProjectionDeleted;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.Updated;
import net.jasperfx.events.daemon.ActionType;
import org.junit.jupiter.api.Test;

/** EventTests/Daemon/EventRangeTests.cs (JasperFx v3.38.1). */
class EventRangeTests {
    private final FakeAgent theAgent = new FakeAgent();

    private EventRange rangeWithFiveEvents() {
        var events = new ArrayList<EventEnvelope<?>>();
        for (int i = 0; i < 5; i++) events.add(Event.of(new AEvent()));
        return new EventRange(new ShardName("name"), 0, 100, theAgent).events(events);
    }

    @Test
    void default_batch_behavior_is_individual() {
        var range = new EventRange(new ShardName("name"), 0, 100, theAgent);
        assertEquals(BatchBehavior.INDIVIDUAL, range.batchBehavior());
    }

    @Test
    void size_with_no_events() {
        var range = new EventRange(new ShardName("name"), 0, 100, theAgent);
        assertEquals(100, range.size());
    }

    @Test
    void size_with_events() {
        assertEquals(5, rangeWithFiveEvents().size());
    }

    @Test
    void skip_event_sequence() {
        var range = rangeWithFiveEvents();
        long sequence = 111;
        for (var event : range.events()) ((Event<?>) event).sequence(sequence++);

        range.skipEventSequence(114);

        assertEquals(List.of(114L), theAgent.skipped);
        assertEquals(4, range.events().size());
    }

    @Test
    void clone_() {
        AggregateCacheSource execution = new NoCache();
        AggregateCacheSource execution2 = new NoCache();

        var range = rangeWithFiveEvents().upstream(List.of(execution, execution2));
        range.batchBehavior(BatchBehavior.COMPOSITE);
        var batch = new NoBatch();
        range.activeBatch(batch);

        var leafName = new ShardName("Bar", "All", 1);
        var cloned = range.cloneForExecutionLeaf(leafName);

        assertEquals(leafName, cloned.shardName());
        assertEquals(range.sequenceFloor(), cloned.sequenceFloor());
        assertEquals(range.sequenceCeiling(), cloned.sequenceCeiling());
        assertSame(range.agent(), cloned.agent());
        assertEquals(range.batchBehavior(), cloned.batchBehavior());
        assertSame(batch, cloned.activeBatch());
        assertEquals(range.events(), cloned.events());
        assertEquals(List.of(execution, execution2), cloned.upstream());
    }

    @Test
    void mark_updated_by_slice_when_stored() {
        var range = rangeWithFiveEvents();

        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "Foo", List.of());
        slice.snapshot(new User("Beast", "Hank McCoy"));
        slice.recordAction(ActionType.STORE);

        range.markSliceAction(User.class, "foo", slice);

        assertEquals(1, range.updates().size());
        var e = assertInstanceOf(Updated.class, range.updates().get(0));
        assertEquals(slice.snapshot(), e.entity());
        assertEquals("foo", e.tenantId());
    }

    @Test
    void mark_updated_by_slice_when_deleted() {
        var range = rangeWithFiveEvents();

        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "Foo", List.of());
        slice.recordAction(ActionType.DELETE);

        range.markSliceAction(User.class, "foo", slice);

        var deleted = range.allRecordedActions().stream().filter(x -> x instanceof ProjectionDeleted).toList();
        assertEquals(1, deleted.size());
        var e = (ProjectionDeleted<?, ?>) deleted.get(0);
        assertEquals(slice.id(), e.identity());
        assertEquals("foo", e.tenantId());
        assertEquals(User.class, e.documentType());
        assertTrue(range.updates().isEmpty(), "a deletion is a recorded action and not an update");
    }

    // ---- JVM only

    /** JVM only: a slice that did nothing leaves no record. */
    @Test
    void a_slice_that_did_nothing_is_not_recorded() {
        var range = rangeWithFiveEvents();
        range.markSliceAction(User.class, "foo", new EventSlice<User, UUID>(UUID.randomUUID(), "foo", List.of()));

        assertTrue(range.allRecordedActions().isEmpty());
    }

    /** JVM only: two ranges of one shard over the same sequences are the same range, and the text names them. */
    @Test
    void a_range_is_its_shard_floor_and_ceiling() {
        var one = new EventRange(new ShardName("name"), 10, 100, theAgent);
        var same = new EventRange(new ShardName("name"), 10, 100, new FakeAgent());
        var other = new EventRange(new ShardName("name"), 10, 101, theAgent);

        assertEquals(one, same);
        assertEquals(one.hashCode(), same.hashCode());
        assertNotEquals(one, other);
        assertEquals("Event range of 'Identity: name:All', 10 to 100", one.toString());
    }

    /** JVM only: the shorter constructors start at the agent's position or at zero. */
    @Test
    void the_shorter_constructors() {
        var byAgent = new EventRange(theAgent, 5, 50);
        assertEquals(theAgent.name(), byAgent.shardName());
        assertEquals(5, byAgent.sequenceFloor());
        assertEquals(50, byAgent.sequenceCeiling());

        var byName = new EventRange(new ShardName("name"), 50);
        assertEquals(0, byName.sequenceFloor());
        assertNull(byName.agent());
    }

    private static final class NoCache implements AggregateCacheSource {
        @Override public <ID, S> AggregateCaching<ID, S> findAggregateCache(Class<S> documentType) { return null; }
    }

    private static final class NoBatch implements ProjectionBatch {
        @Override public void execute() { }
        @Override public void quickAppendEventWithVersion(StreamAction action, Event<?> event) { }
        @Override public void updateStreamVersion(StreamAction action) { }
        @Override public void quickAppendEvents(StreamAction action) { }
        @Override public void publishMessage(Object message, String tenantId) { }
        @Override public void publishMessage(Object message, MessageMetadata metadata) { }
        @Override public void recordProgress(EventRange range) { }
        @Override public StorageOperations sessionForTenant(String tenantId) { return null; }
        @Override public void close() { }
    }
}
