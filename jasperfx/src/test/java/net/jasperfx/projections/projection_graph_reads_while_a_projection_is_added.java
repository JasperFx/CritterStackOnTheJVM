package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.jasperfx.events.daemon.AggregationScope;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventTests/Projections/projection_graph_reads_while_a_projection_is_added.cs (JasperFx v3.38.1):
 * the graph's list of projections is replaced as a whole on each registration, so a reader that is going through
 * it while a projection is added is not disturbed. The reader of the second fact is held inside its pass by a
 * barrier while the test adds a projection, so the overlap is a held gate and not a guess about timing.
 *
 * <p>Left out: {@code an_aggregator_lookup_in_flight_survives_an_add}; the graph holds no live aggregators.
 */
class projection_graph_reads_while_a_projection_is_added {
    private static final long TIMEOUT_SECONDS = 30;

    private final FakeGraph theGraph = new FakeGraph();

    static class Target {
    }

    static class Other {
    }

    private static class Source implements ProjectionSource {
        private final String name;
        private final AsyncOptions options = new AsyncOptions();

        Source(String name) {
            this.name = name;
        }

        @Override public String name() { return name; }
        @Override public int version() { return 1; }
        @Override public SubscriptionType type() { return SubscriptionType.EVENT_PROJECTION; }
        @Override public ProjectionLifecycle lifecycle() { return ProjectionLifecycle.INLINE; }
        @Override public List<ShardName> shardNames() { return List.of(ShardName.compose(name, 1)); }
        @Override public Class<?> implementationType() { return getClass(); }
        @Override public List<AsyncShard> shards() { return List.of(); }
        @Override public AsyncOptions options() { return options; }
        @Override public InlineProjection buildForInline() { throw new UnsupportedOperationException(); }
        @Override public Collection<Class<?>> publishedTypes() { return List.of(); }
    }

    private static class AggregateSource extends Source implements AggregateProjection {
        private final Class<?> aggregateType;

        AggregateSource(Class<?> aggregateType) {
            super(aggregateType.getSimpleName());
            this.aggregateType = aggregateType;
        }

        @Override public Class<?> identityType() { return Object.class; }
        @Override public Class<?> aggregateType() { return aggregateType; }
        @Override public AggregationScope scope() { return AggregationScope.MULTI_STREAM; }
        @Override public List<Class<?>> allEventTypes() { return List.of(); }
    }

    // an aggregate projection that holds whoever reads its aggregate type at the gate twice: once to say the
    // reader is in its pass, and once more to let it go on after the add
    private static final class HeldAggregate extends AggregateSource {
        private final CyclicBarrier gate;
        private final AtomicBoolean released = new AtomicBoolean();

        HeldAggregate(CyclicBarrier gate) {
            super(Other.class);
            this.gate = gate;
        }

        @Override public String name() { return "Held"; }

        @Override
        public Class<?> aggregateType() {
            if (!released.getAndSet(true)) {
                try {
                    gate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    gate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return Other.class;
        }
    }

    private List<String> names(List<ProjectionSource> sources) {
        return sources.stream().map(ProjectionSource::name).toList();
    }

    @Test
    void an_enumeration_of_all_is_not_disturbed_by_an_add() {
        theGraph.add(new Source("One"), ProjectionLifecycle.INLINE);
        theGraph.add(new Source("Two"), ProjectionLifecycle.INLINE);

        var names = new ArrayList<String>();
        for (var registered : theGraph.all()) {
            names.add(registered.name());
            if (names.size() == 1) theGraph.add(new Source("Three"), ProjectionLifecycle.INLINE);
        }

        // the pass read the list it started with, and the add is in the next one
        assertEquals(List.of("One", "Two"), names);
        assertEquals(List.of("One", "Two", "Three"), names(theGraph.all()));
    }

    @Test
    void an_aggregate_lookup_in_flight_survives_an_add() throws Exception {
        var gate = new CyclicBarrier(2);
        theGraph.add(new HeldAggregate(gate), ProjectionLifecycle.INLINE);
        var target = new AggregateSource(Target.class);
        theGraph.add(target, ProjectionLifecycle.INLINE);

        var lookup = CompletableFuture.supplyAsync(() -> theGraph.tryFindAggregate(Target.class));

        // the lookup is inside its pass over the projections, on the held one
        gate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        theGraph.add(new Source("Added"), ProjectionLifecycle.INLINE);

        gate.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        assertSame(target, lookup.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    @Test
    void a_store_adding_after_it_was_built_publishes_a_new_snapshot() {
        theGraph.add(new Source("One"), ProjectionLifecycle.INLINE);
        var before = theGraph.all();

        theGraph.addAfterTheStoreWasBuilt(new Source("Two"));

        assertEquals(List.of("One"), names(before));
        assertEquals(List.of("One", "Two"), names(theGraph.all()));
    }
}
