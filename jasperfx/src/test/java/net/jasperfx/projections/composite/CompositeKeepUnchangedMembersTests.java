package net.jasperfx.projections.composite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.FakeEventDatabase;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.FakeAgent;
import net.jasperfx.projections.ProjectionSource;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.ShardState;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventTests/Projections/Composite/CompositeKeepUnchangedMembersTests.cs (JasperFx v3.38.1): a
 * composite that keeps its unchanged members through a rebuild.
 *
 * <p>The C# class runs a {@code CompositeExecution}, which is the daemon's. What the model owns is here: which
 * members a rebuild clears, and which range a kept member is handed
 * ({@link ExecutionStage#memberRange}). The two facts about the range are run on that rule, with the position a
 * member is kept through given where the C# execution reads it from the member's progress row.
 *
 * <p>Left out, as the execution's: {@code members_in_lockstep_with_the_composite_are_not_kept},
 * {@code off_by_default_every_member_replays_and_no_member_row_is_read} and
 * {@code the_composite_hands_its_executions_the_setting}.
 */
class CompositeKeepUnchangedMembersTests {
    private static final class CountingDatabase extends FakeEventDatabase {
        int progressReads;

        @Override
        public long projectionProgressFor(ShardName name) {
            progressReads++;
            for (var state : allProgress) {
                if (state.shardName().equals(name.identity())) return state.sequence();
            }
            return 0;
        }

        void seed(String identity, long position) {
            allProgress.add(new ShardState(identity, position));
        }
    }

    private final CountingDatabase theDatabase = new CountingDatabase();
    private final ShardName theShardName = new ShardName("Composite", ShardName.ALL, 1);

    private EventRange range(RecordingBatch batch, long floor, long ceiling) {
        var events = new ArrayList<EventEnvelope<?>>();
        for (var sequence = floor + 1; sequence <= ceiling; sequence++) events.add(Event.of(new AEvent()).sequence(sequence));
        return new EventRange(new FakeAgent(theShardName), floor, ceiling).events(events).activeBatch(batch);
    }

    private static List<Long> sequences(EventRange range) {
        return range.events().stream().map(EventEnvelope::sequence).toList();
    }

    @Test
    void a_member_ahead_of_the_composite_skips_the_replay_up_to_its_own_row() {
        // the kept member ran to 10 under its current version. The composite was bumped, so its row is new.
        var batch = new RecordingBatch();
        var kept = new ShardName("Kept", ShardName.ALL, 1);
        var changed = new ShardName("Changed", ShardName.ALL, 1);

        var keptRanges = new ArrayList<EventRange>();
        var changedRanges = new ArrayList<EventRange>();
        for (var bounds : List.of(new long[] {0, 5}, new long[] {5, 10}, new long[] {10, 15})) {
            var composite = range(batch, bounds[0], bounds[1]);
            var keptRange = ExecutionStage.memberRange(composite, kept, 10);
            if (keptRange != null) keptRanges.add(keptRange);
            changedRanges.add(ExecutionStage.memberRange(composite, changed, 0));
        }

        // the kept member did nothing until the replay passed its row, then picked up from there
        assertEquals(1, keptRanges.size());
        assertEquals(10, keptRanges.get(0).sequenceFloor());
        assertEquals(List.of(11L, 12L, 13L, 14L, 15L), sequences(keptRanges.get(0)));

        // the changed member replayed everything
        assertEquals(List.of(5L, 10L, 15L), changedRanges.stream().map(EventRange::sequenceCeiling).toList());

        // the kept member recorded progress once, from its own row on
        assertEquals(
            List.of("Changed:All 0-5", "Changed:All 5-10", "Kept:All 10-15", "Changed:All 10-15"),
            batch.progress.stream().map(x -> x.shardName().identity() + " " + x.sequenceFloor() + "-" + x.sequenceCeiling()).toList());
    }

    @Test
    void a_range_that_straddles_the_kept_row_hands_the_member_only_the_events_after_it() {
        var batch = new RecordingBatch();
        var composite = range(batch, 0, 10);

        var kept = ExecutionStage.memberRange(composite, new ShardName("Kept", ShardName.ALL, 1), 7);
        var changed = ExecutionStage.memberRange(composite, new ShardName("Changed", ShardName.ALL, 1), 0);

        assertEquals(7, kept.sequenceFloor());
        assertEquals(10, kept.sequenceCeiling());
        assertEquals(List.of(8L, 9L, 10L), sequences(kept));

        assertEquals(10, changed.events().size());

        // its progress moves its own row on from 7, where a range from 0 would insert a second one
        assertEquals(7, batch.progress.get(0).sequenceFloor());
        assertEquals(10, batch.progress.get(0).sequenceCeiling());
    }

    @Test
    void a_multi_stage_composite_does_not_keep_members() {
        var composite = new CompositeProjection("Composite");
        composite.keepUnchangedMembers(true);
        composite.stageFor(1).add(new FakeReplayMember("A"));
        composite.stageFor(2).add(new FakeReplayMember("B"));

        assertFalse(composite.keepsUnchangedMembers());
    }

    @Test
    void off_by_default_a_rebuild_tears_down_every_member() {
        var composite = compositeOf("A", "B");
        composite.keepUnchangedMembers(false);
        theDatabase.seed("A:All", 10);

        assertEquals(List.of("A", "B"), names(composite.membersToTearDown(theDatabase)));
        assertEquals(0, theDatabase.progressReads);
    }

    @Test
    void after_a_bump_a_rebuild_leaves_the_members_ahead_of_the_composite_standing() {
        var composite = compositeOf("A", "B");

        // A kept its version and ran to 10; B was bumped, so its current version has no row; the composite was
        // bumped too, so its current version has no row either
        theDatabase.seed("A:All", 10);

        assertEquals(List.of("B"), names(composite.membersToTearDown(theDatabase)));
    }

    @Test
    void a_rebuild_with_no_bump_tears_down_every_member() {
        var composite = compositeOf("A", "B");

        // everything in lockstep: a rebuild to repair data, not to pick up a new version
        theDatabase.seed("Composite:All", 10);
        theDatabase.seed("A:All", 10);
        theDatabase.seed("B:All", 10);

        assertEquals(List.of("A", "B"), names(composite.membersToTearDown(theDatabase)));
    }

    @Test
    void a_multi_stage_composite_tears_down_every_member() {
        var composite = new CompositeProjection("Composite");
        composite.keepUnchangedMembers(true);
        composite.stageFor(1).add(new FakeReplayMember("A"));
        composite.stageFor(2).add(new FakeReplayMember("B"));
        theDatabase.seed("A:All", 10);

        assertEquals(List.of("A", "B"), names(composite.membersToTearDown(theDatabase)));
    }

    // ---- JVM only

    @Test
    void the_setting_is_off_by_default_and_a_single_stage_composite_honors_it() {
        var composite = new CompositeProjection("Composite");
        composite.stageFor(1).add(new FakeReplayMember("A"));
        assertFalse(composite.keepUnchangedMembers());
        assertFalse(composite.keepsUnchangedMembers());

        composite.keepUnchangedMembers(true);
        assertTrue(composite.keepsUnchangedMembers());
    }

    @Test
    void a_rebuild_for_one_tenant_reads_the_members_rows_of_that_tenant() {
        var composite = compositeOf("A", "B");
        theDatabase.seed("A:All:tenant1", 10);
        theDatabase.seed("B:All", 10);

        var parent = ShardName.compose("Composite", ShardName.ALL, "tenant1", composite.version());

        assertEquals(List.of("B"), names(composite.membersToTearDown(theDatabase, parent)));
    }

    @Test
    void a_nested_composite_is_always_torn_down() {
        var composite = new CompositeProjection("Composite");
        composite.keepUnchangedMembers(true);
        var inner = new CompositeProjection("Inner");
        inner.stageFor(1).add(new FakeReplayMember("Leaf"));
        composite.stageFor(1).add(inner);
        composite.stageFor(1).add(new FakeReplayMember("A"));
        theDatabase.seed("Inner:All", 10);
        theDatabase.seed("A:All", 10);

        assertEquals(List.of("Inner"), names(composite.membersToTearDown(theDatabase)));
        assertNull(theDatabase.allProgress.stream().filter(x -> x.shardName().equals("Composite:All")).findFirst().orElse(null));
    }

    private static List<String> names(List<ProjectionSource> members) {
        return members.stream().map(ProjectionSource::name).toList();
    }

    private static CompositeProjection compositeOf(String... members) {
        var composite = new CompositeProjection("Composite");
        composite.keepUnchangedMembers(true);
        for (var name : members) composite.stageFor(1).add(new FakeReplayMember(name));
        return composite;
    }
}
