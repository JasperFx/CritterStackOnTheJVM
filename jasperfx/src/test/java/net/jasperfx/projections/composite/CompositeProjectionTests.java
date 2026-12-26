package net.jasperfx.projections.composite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.projections.IdentityAccessClass;
import net.jasperfx.projections.JasperFxProjection;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.SubscriptionType;
import org.junit.jupiter.api.Test;

/**
 * The composite projection as it is declared. The first three facts are ported from
 * EventTests/RegisteredShardNamesTests.cs (JasperFx v3.38.1), the ones that read the composite alone;
 * {@code a_composite_does_not_park} is from EventTests/Daemon/Parking/parked_identity_contracts.cs. The rest is
 * JVM only.
 */
class CompositeProjectionTests {
    private static CompositeProjection telehealthComposite() {
        var composite = new CompositeProjection("TelehealthComposite");
        composite.stageFor(1).add(new FakeReplayMember("Appointment"));
        composite.stageFor(1).add(new FakeReplayMember("Board"));
        composite.stageFor(2).add(new FakeReplayMember("ProviderShift"));
        return composite;
    }

    private static List<String> identities(List<ShardName> names) {
        return names.stream().map(ShardName::identity).toList();
    }

    @Test
    void constituent_names_carry_the_composite_tenant_binding() {
        // a composite bound to a tenant runs every member under that tenant, so that is the row each writes
        var names = telehealthComposite()
            .constituentShardNames(ShardName.compose("TelehealthComposite", ShardName.ALL, "tenant-a", 1));

        assertEquals(List.of("Appointment:All:tenant-a", "Board:All:tenant-a", "ProviderShift:All:tenant-a"), identities(names));
    }

    @Test
    void a_nested_composite_contributes_its_own_members() {
        var inner = new CompositeProjection("Inner");
        inner.stageFor(1).add(new FakeReplayMember("Leaf"));
        var outer = new CompositeProjection("Outer");
        outer.stageFor(1).add(inner);

        assertEquals(List.of("Inner:All", "Leaf:All"), identities(outer.constituentShardNames()));
        var leaf = outer.constituentShardNames().stream().filter(x -> x.name().equals("Leaf")).findFirst().orElseThrow();
        assertEquals("Inner", leaf.compositeParentName());
    }

    @Test
    void a_constituent_names_its_composite_and_stage() {
        var names = telehealthComposite().constituentShardNames();

        var shift = names.stream().filter(x -> x.name().equals("ProviderShift")).findFirst().orElseThrow();
        assertEquals("TelehealthComposite", shift.compositeParentName());
        assertEquals(2, shift.stageNumber());
        assertNull(telehealthComposite().shardNames().get(0).compositeParentName());
    }

    @Test
    void a_composite_does_not_park() {
        var composite = new CompositeProjection("both");

        assertEquals(IdentityAccessClass.NOT_SUPPORTED, composite.identityAccess().accessClass());
        assertFalse(composite.identityAccess().canPark());
        assertTrue(composite.identityAccess().reason().contains("pauses"));
    }

    // ---- JVM only

    @Test
    void it_describes_itself_as_one_shard_at_version_0() {
        var composite = telehealthComposite();

        assertEquals("TelehealthComposite", composite.name());
        assertEquals(0, composite.version());
        assertEquals(ProjectionLifecycle.ASYNC, composite.lifecycle());
        assertEquals(SubscriptionType.COMPOSITE_PROJECTION, composite.type());
        assertEquals(List.of("TelehealthComposite:All"), identities(composite.shardNames()));

        var shard = composite.shards().get(0);
        assertEquals("TelehealthComposite:All", shard.name().identity());
        assertSame(composite, shard.source());
        assertSame(composite.options(), shard.options());
    }

    @Test
    void it_runs_asynchronously_only_and_its_members_apply_the_events() {
        var composite = telehealthComposite();

        assertEquals("Composite Projections must run asynchronously",
            assertThrows(UnsupportedOperationException.class, composite::buildForInline).getMessage());
        assertThrows(UnsupportedOperationException.class, () -> composite.apply(null, List.of()));
    }

    @Test
    void the_stages_are_numbered_from_1_and_made_when_first_asked_for() {
        var composite = new CompositeProjection("Composite");

        assertEquals(1, composite.stages().size());
        assertSame(composite.stageFor(1), composite.stageFor(1));
        assertEquals(3, composite.stageFor(3).order());
        assertEquals(2, composite.stages().size());
        assertEquals("The stages of a CompositeProjection are 1-based",
            assertThrows(IllegalArgumentException.class, () -> composite.stageFor(0)).getMessage());
    }

    @Test
    void a_bare_projection_joins_as_a_composite_projection_source() {
        class Bare implements JasperFxProjection {
            @Override
            public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
            }
        }
        var composite = new CompositeProjection("Composite");
        var bare = new Bare();

        var source = composite.addProjection(bare, 2);
        composite.add(new FakeReplayMember("A"));

        assertSame(bare, source.inner());
        assertEquals(List.of("A", "Bare"), composite.allProjections().stream().map(x -> x.name()).toList());
        assertEquals(List.of(source), composite.stageFor(2).projections());
    }

    static class One {
    }

    static class Two {
    }

    static class Own {
    }

    @Test
    void its_published_types_are_its_members_then_its_own_once_each() {
        class Publishes extends net.jasperfx.projections.ProjectionBase implements JasperFxProjection {
            Publishes(Class<?>... types) {
                for (var type : types) registerPublishedType(type);
            }

            @Override
            public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
            }
        }
        var composite = new CompositeProjection("Composite");
        composite.options().deleteViewTypeOnTeardown(Own.class);
        composite.addProjection(new Publishes(One.class, Two.class));
        composite.addProjection(new Publishes(Two.class), 2);

        assertEquals(List.of(One.class, Two.class, Own.class), List.copyOf(composite.publishedTypes()));
    }
}
