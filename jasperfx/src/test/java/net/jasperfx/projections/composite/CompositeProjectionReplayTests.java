package net.jasperfx.projections.composite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.jasperfx.projections.ShardName;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventTests/Projections/Composite/CompositeProjectionReplayTests.cs (JasperFx v3.38.1): the facts
 * about the composite as it is declared. The two {@code member_stages_} facts read the name a stage gives a
 * member ({@link ProjectionStage#memberShardName}), which is the name the C# stage builds the member's execution
 * under.
 *
 * <p>Left out, as the daemon's: the facts about replay executors and the single pass
 * ({@code source_declines_replay_executor_when_a_member_cannot_participate},
 * {@code source_builds_a_composite_replay_executor_when_eligible},
 * {@code execution_builds_replay_executor_when_eligible}, {@code execution_declines_replay_executor_when_not_eligible},
 * {@code single_pass_fans_one_page_to_every_member_and_commits_one_batch},
 * {@code members_inherit_the_composite_mode_so_rebuilds_suppress_side_effects}).
 */
class CompositeProjectionReplayTests {
    @Test
    void empty_composite_is_not_eligible_for_single_pass_replay() {
        var composite = new CompositeProjection("Composite");
        assertFalse(composite.isEligibleForReplay());
    }

    @Test
    void eligible_when_every_member_can_participate() {
        var composite = new CompositeProjection("Composite");
        composite.stageFor(1).add(new FakeReplayMember("A", true));
        composite.stageFor(2).add(new FakeReplayMember("B", true));

        assertTrue(composite.isEligibleForReplay());
    }

    @Test
    void not_eligible_when_any_member_is_custom_sliced() {
        var composite = new CompositeProjection("Composite");
        composite.stageFor(1).add(new FakeReplayMember("A", true));
        composite.stageFor(1).add(new FakeReplayMember("CustomSliced", false));

        assertFalse(composite.isEligibleForReplay());
    }

    @Test
    void member_stages_inherit_a_store_global_parent_binding() {
        // with no tenant on the composite's shard, the members stay store-global
        var stage = new ProjectionStage(1);
        var a = new FakeReplayMember("A");
        var b = new FakeReplayMember("B");
        stage.add(a);
        stage.add(b);

        var parent = ShardName.compose("Composite", 2);

        assertNull(stage.memberShardName(a, parent).tenantId());
        assertNull(stage.memberShardName(b, parent).tenantId());
    }

    @Test
    void member_stages_inherit_the_parent_tenant_binding() {
        // when the composite is caught up or rebuilt for one tenant, its shard name carries that tenant, and
        // each member's must too: otherwise every tenant's member writes the same store-global progress row
        var stage = new ProjectionStage(1);
        var a = new FakeReplayMember("A");
        var b = new FakeReplayMember("B");
        stage.add(a);
        stage.add(b);

        var parent = ShardName.compose("Composite", ShardName.ALL, "tenant1", 2);

        assertEquals(
            List.of("A:All:tenant1", "B:All:tenant1"),
            List.of(stage.memberShardName(a, parent).identity(), stage.memberShardName(b, parent).identity()));
    }
}
