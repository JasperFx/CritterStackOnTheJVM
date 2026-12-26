package net.jasperfx.projections.composite;

import java.util.ArrayList;
import java.util.List;
import net.jasperfx.events.CanWrapEvent;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.projections.AggregateCacheSource;
import net.jasperfx.projections.BatchBehavior;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.ShardName;

/**
 * The rules of running one stage of a composite on a range, without the running: which range a member is handed,
 * and what the stage hands on to the next. JasperFx's {@code ExecutionStage} runs its members in parallel on
 * tasks; the daemon does that here, and calls these in between.
 */
public final class ExecutionStage {
    private ExecutionStage() {
    }

    /**
     * The range a member of the composite processes, or null when the member is skipped.
     *
     * <p>A member kept from before a rebuild has already processed the events up to its own progress
     * ({@code keptThrough}): it is skipped when that is at or past the range's ceiling, and handed only the
     * events after it when the range straddles it. Every member writes into the composite's batch, so that its
     * progress and its documents commit with the composite's own progress.
     *
     * <p>The member's progress over its range is recorded in the composite's batch here, before the member runs:
     * a member that is skipped records nothing, so its row stays where it was. The daemon calls this for the
     * members of a stage side by side, so a batch takes {@code recordProgress} from several threads.
     *
     * @param keptThrough the member's own progress when it is kept, 0 otherwise
     * @throws IllegalStateException when the range has no batch, or the member's range would not write into the
     *                               composite's batch
     */
    public static EventRange memberRange(EventRange range, ShardName member, long keptThrough) {
        if (keptThrough >= range.sequenceCeiling()) return null;
        if (range.activeBatch() == null) {
            throw new IllegalStateException("The range of composite member '" + member.identity() + "' has no batch to write into");
        }

        EventRange cloned;
        if (keptThrough > range.sequenceFloor()) {
            var events = new ArrayList<EventEnvelope<?>>();
            if (range.events() != null) {
                for (var event : range.events()) {
                    if (event.sequence() > keptThrough) events.add(event);
                }
            }
            cloned = new EventRange(member, keptThrough, range.sequenceCeiling(), range.agent())
                .events(events)
                .activeBatch(range.activeBatch())
                .upstream(range.upstream());
        } else {
            cloned = range.cloneForExecutionLeaf(member);
        }
        cloned.batchBehavior(BatchBehavior.COMPOSITE);

        if (cloned.activeBatch() != range.activeBatch()) {
            throw new IllegalStateException("Composite member '" + member.identity()
                + "' is not writing into the shared composite batch; its progression could commit ahead of its read-model writes.");
        }

        // the member's own progress is recorded even though it commits with the composite's
        cloned.activeBatch().recordProgress(cloned);

        return cloned;
    }

    /**
     * Hands a finished stage's results to the stages after it: each member that ran is a source of cached
     * documents for the range, and what the members stored and deleted goes to the front of the range's events
     * as {@code Updated} and {@code ProjectionDeleted} events. Called once, after every member of the stage has
     * finished.
     *
     * @param ran the members that processed the range, as the sources of what they cached
     * @param memberRanges the ranges those members processed
     */
    public static void propagate(EventRange range, List<? extends AggregateCacheSource> ran, List<EventRange> memberRanges) {
        range.upstream().addAll(ran);

        var actions = new ArrayList<EventEnvelope<?>>();
        for (var memberRange : memberRanges) {
            for (CanWrapEvent action : memberRange.allRecordedActions()) actions.add(action.toEvent());
        }
        range.events().addAll(0, actions);
    }
}
