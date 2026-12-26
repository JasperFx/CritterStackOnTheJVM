package net.jasperfx.projections.composite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.ProjectionDeleted;
import net.jasperfx.events.Updated;
import net.jasperfx.events.daemon.ActionType;
import net.jasperfx.projections.AggregateCacheSource;
import net.jasperfx.projections.AggregateCaching;
import net.jasperfx.projections.BatchBehavior;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.FakeAgent;
import net.jasperfx.projections.ShardName;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventTests/Projections/Composite/ExecutionStageTests.cs (JasperFx v3.38.1). The stage's rules are
 * static functions here and the daemon runs the members, so the test runs them one after another where the C#
 * stage starts a task for each.
 */
class ExecutionStageTests {
    private static final class NoCache implements AggregateCacheSource {
        @Override
        public <ID, S> AggregateCaching<ID, S> findAggregateCache(Class<S> documentType) {
            return null;
        }
    }

    @Test
    void members_record_and_process_against_the_shared_composite_batch() {
        var batch = new RecordingBatch();
        var parent = new EventRange(ShardName.compose("Cmp"), 0, 5, new FakeAgent())
            .events(new ArrayList<>())
            .activeBatch(batch);

        var seenBatches = new ArrayList<Object>();
        var ran = new ArrayList<AggregateCacheSource>();
        var memberRanges = new ArrayList<EventRange>();
        for (var name : List.of("CmpTrip", "CmpTripCount")) {
            // must not throw the shared-batch guard
            var range = ExecutionStage.memberRange(parent, ShardName.compose(name), 0);
            seenBatches.add(range.activeBatch());
            ran.add(new NoCache());
            memberRanges.add(range);
        }
        ExecutionStage.propagate(parent, ran, memberRanges);

        // every member processed against the same batch, and each recorded its progress into it, so the progress
        // and the writes are committed together
        assertEquals(2, seenBatches.size());
        for (var seen : seenBatches) assertSame(batch, seen);
        assertEquals(2, batch.progress.size());
        assertEquals(List.of("CmpTrip:All", "CmpTripCount:All"), batch.progress.stream().map(x -> x.shardName().identity()).toList());
    }

    // ---- JVM only: the rules one by one

    @Test
    void a_member_range_is_the_composites_range_under_the_members_name_in_the_composites_batch() {
        var batch = new RecordingBatch();
        var events = new ArrayList<EventEnvelope<?>>(List.of(Event.of(new AEvent()).sequence(1)));
        var parent = new EventRange(ShardName.compose("Cmp"), 0, 5, new FakeAgent()).events(events).activeBatch(batch);

        var member = ExecutionStage.memberRange(parent, ShardName.compose("Member"), 0);

        assertNotSame(parent, member);
        assertEquals("Member:All", member.shardName().identity());
        assertEquals(0, member.sequenceFloor());
        assertEquals(5, member.sequenceCeiling());
        assertSame(events, member.events());
        assertSame(parent.upstream(), member.upstream());
        assertEquals(BatchBehavior.COMPOSITE, member.batchBehavior());
        assertEquals(BatchBehavior.INDIVIDUAL, parent.batchBehavior());
    }

    @Test
    void a_range_with_no_batch_is_refused() {
        var parent = new EventRange(ShardName.compose("Cmp"), 0, 5, new FakeAgent()).events(new ArrayList<>());

        var ex = assertThrows(IllegalStateException.class, () -> ExecutionStage.memberRange(parent, ShardName.compose("Member"), 0));

        assertTrue(ex.getMessage().contains("'Member:All'"), ex.getMessage());
    }

    @Test
    void a_member_kept_through_the_whole_range_is_skipped_and_records_nothing() {
        var batch = new RecordingBatch();
        var parent = new EventRange(ShardName.compose("Cmp"), 0, 5, new FakeAgent()).events(new ArrayList<>()).activeBatch(batch);

        assertNull(ExecutionStage.memberRange(parent, ShardName.compose("Kept"), 5));
        assertNull(ExecutionStage.memberRange(parent, ShardName.compose("Kept"), 9));
        assertTrue(batch.progress.isEmpty());
    }

    @Test
    void a_finished_stage_hands_its_members_and_what_they_recorded_to_the_next() {
        var batch = new RecordingBatch();
        var original = Event.of(new AEvent()).sequence(1);
        var parent = new EventRange(ShardName.compose("Cmp"), 0, 5, new FakeAgent())
            .events(new ArrayList<>(List.of(original)))
            .activeBatch(batch);

        var first = ExecutionStage.memberRange(parent, ShardName.compose("First"), 0);
        var second = ExecutionStage.memberRange(parent, ShardName.compose("Second"), 0);

        var stored = new EventSlice<String, UUID>(UUID.randomUUID(), "t1", List.of());
        stored.snapshot("stored by the first member");
        stored.recordAction(ActionType.STORE);
        first.markSliceAction(String.class, "t1", stored);

        var deleted = new EventSlice<String, UUID>(UUID.randomUUID(), "t2", List.of());
        deleted.recordAction(ActionType.DELETE);
        second.markSliceAction(String.class, "t2", deleted);

        var firstMember = new NoCache();
        var secondMember = new NoCache();
        ExecutionStage.propagate(parent, List.of(firstMember, secondMember), List.of(first, second));

        assertEquals(List.of(firstMember, secondMember), parent.upstream());

        // what the members stored and deleted is at the front of the events the next stage reads
        assertEquals(3, parent.events().size());
        var updated = assertInstanceOf(Updated.class, parent.events().get(0).data());
        assertEquals("stored by the first member", updated.entity());
        assertEquals("t1", parent.events().get(0).tenantId());
        var removed = assertInstanceOf(ProjectionDeleted.class, parent.events().get(1).data());
        assertEquals(deleted.id(), removed.identity());
        assertSame(original, parent.events().get(2));
    }
}
