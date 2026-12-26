package net.jasperfx.projections.composite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.FakeAgent;
import net.jasperfx.projections.JasperFxProjection;
import net.jasperfx.projections.ProjectionBase;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.ProjectionVersion;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.SubscriptionType;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventTests/Projections/Composite/CompositeProjectionSourceTests.cs (JasperFx v3.38.1). The three
 * {@code execution_} facts run {@link CompositeProjectionSource#processRange}, which is what the C# source's
 * execution does to a range.
 *
 * <p>Left out: {@code builds_no_replay_executor}; replay executors are the daemon's.
 */
class CompositeProjectionSourceTests {
    static class BareProjection implements JasperFxProjection {
        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        }
    }

    @ProjectionVersion(3)
    static class VersionedProjection extends BareProjection {
    }

    static class FakeView {
    }

    static class ProjectionBaseMember extends ProjectionBase implements JasperFxProjection {
        ProjectionBaseMember() {
            registerPublishedType(FakeView.class);
        }

        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        }
    }

    static class RecordingProjection implements JasperFxProjection {
        final Map<StorageOperations, List<EventEnvelope<?>>> applied = new IdentityHashMap<>();

        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
            applied.put(operations, List.copyOf(events));
        }
    }

    @Test
    void wraps_a_bare_projection_with_defaults() {
        var source = new CompositeProjectionSource(new BareProjection());

        assertEquals("BareProjection", source.name());
        assertEquals(1, source.version());
        assertEquals(ProjectionLifecycle.ASYNC, source.lifecycle());
        assertEquals(SubscriptionType.EVENT_PROJECTION, source.type());
        assertSame(BareProjection.class, source.implementationType());

        // a bare projection that is not a ProjectionBase declares neither storage nor teardown, so there is
        // nothing to adopt
        assertTrue(source.publishedTypes().isEmpty());
    }

    @Test
    void reads_the_projection_version_attribute() {
        var source = new CompositeProjectionSource(new VersionedProjection());

        assertEquals(3, source.version());
    }

    @Test
    void adopts_options_and_published_types_from_a_projection_base_member() {
        // without the member's options and published types, a rebuild of the composite clears nothing of this
        // member and replays onto the rows of the run before
        var projection = new ProjectionBaseMember();

        var source = new CompositeProjectionSource(projection);

        assertSame(projection.options(), source.options());
        assertEquals(List.of(FakeView.class), List.copyOf(source.publishedTypes()));

        // the name and the version are deliberately not adopted: they make this member's shard identity, and
        // changing them would orphan every stored progress row
        assertEquals("ProjectionBaseMember", source.name());
        assertEquals(1, source.version());
    }

    @Test
    void shard_names_are_the_projection_name_with_the_all_key() {
        var source = new CompositeProjectionSource(new BareProjection());

        assertEquals(1, source.shardNames().size());
        var shardName = source.shardNames().get(0);
        assertEquals("BareProjection", shardName.name());
        assertEquals(ShardName.ALL, shardName.shardKey());

        assertEquals(1, source.shards().size());
        var shard = source.shards().get(0);
        assertEquals(shardName.identity(), shard.name().identity());
        assertSame(source.options(), shard.options());
    }

    @Test
    void does_not_support_inline_execution() {
        var source = new CompositeProjectionSource(new BareProjection());

        assertThrows(UnsupportedOperationException.class, source::buildForInline);
    }

    @Test
    void execution_applies_events_per_tenant_through_the_batch_session() {
        var projection = new RecordingProjection();
        var source = new CompositeProjectionSource(projection);

        var batch = new RecordingBatch();
        var range = new EventRange(ShardName.compose("Cmp"), 0, 3, new FakeAgent())
            .events(new ArrayList<>(List.of(
                Event.of(new AEvent()).tenantId("t1"),
                Event.of(new AEvent()).tenantId("t2"),
                Event.of(new AEvent()).tenantId("t1"))))
            .activeBatch(batch);

        source.processRange(range);

        assertEquals(2, projection.applied.size());
        assertEquals(2, projection.applied.get(batch.sessions.get("t1")).size());
        assertEquals(1, projection.applied.get(batch.sessions.get("t2")).size());
    }

    @Test
    void execution_does_not_dispose_the_shared_batch_but_does_dispose_its_sessions() {
        // every stage of a composite writes into one batch so that the whole composite commits together. A
        // stage that closed the batch it is handed would commit the earlier stages and leave the later ones
        // writing into a closed session.
        var source = new CompositeProjectionSource(new RecordingProjection());

        var batch = new RecordingBatch();
        var range = new EventRange(ShardName.compose("Cmp"), 0, 1, new FakeAgent())
            .events(new ArrayList<>(List.of(Event.of(new AEvent()).tenantId("t1"))))
            .activeBatch(batch);

        source.processRange(range);

        assertFalse(batch.wasClosed);
        assertTrue(batch.sessions.get("t1").wasClosed);
    }

    @Test
    void execution_is_a_no_op_without_a_matching_active_batch() {
        var projection = new RecordingProjection();
        var source = new CompositeProjectionSource(projection);

        var range = new EventRange(ShardName.compose("Cmp"), 0, 1, new FakeAgent())
            .events(new ArrayList<>(List.of(Event.of(new AEvent()))));

        source.processRange(range);

        assertTrue(projection.applied.isEmpty());
    }
}
