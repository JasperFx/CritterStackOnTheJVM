package plainjava;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.MessageSink;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.daemon.ProjectionStorage;
import net.jasperfx.projections.EventProjectionBase;
import net.jasperfx.projections.InvalidProjectionException;
import net.jasperfx.projections.JasperFxProjection;
import net.jasperfx.projections.MultiStreamProjection;
import net.jasperfx.projections.ProjectionGraph;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.ProjectionTableResolver;
import net.jasperfx.projections.ProjectionTeardownPlan;
import net.jasperfx.projections.ProjectionVersion;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.SubscriptionType;
import net.jasperfx.projections.ValidatedProjection;
import net.jasperfx.projections.composite.CompositeProjection;
import org.junit.jupiter.api.Test;

/**
 * Issue #29: event projections, a composite and the graph a store registers them in, written in plain Java and
 * compiled by javac alone. An event projection is written either as one overridden method or as handlers
 * registered by event class; nothing is found by a method's name and no annotation processor runs.
 */
class PlainJavaProjectionGraphTests {
    public record OrderPlaced(UUID orderId, double amount) {}

    public record OrderCancelled(UUID orderId) {}

    public record OrderLine(UUID orderId, double amount) {}

    public static final class OrderTotal {
        public UUID id;
        public double total;
    }

    /** A store's session, as a store would hand it to its projections. */
    static final class Session implements StorageOperations {
        final List<Object> stored = new ArrayList<>();
        final List<Object> deleted = new ArrayList<>();

        @Override
        public <S, ID> ProjectionStorage<S, ID> fetchProjectionStorage(Class<S> documentType, String tenantId) {
            throw new UnsupportedOperationException();
        }

        @Override public boolean enableSideEffectsOnInlineProjections() { return false; }
        @Override public MessageSink messageSink() { throw new UnsupportedOperationException(); }
        @Override public <T> T load(Class<T> type, Object id) { return null; }
        @Override public void close() { }
    }

    /** What a store ships as its own event projection base: the session type, and how a document is stored. */
    abstract static class EventProjection extends EventProjectionBase<Session> {
        EventProjection() {
            super(Session.class);
        }

        @Override
        protected void storeEntity(Session session, Object entity) {
            session.stored.add(entity);
        }
    }

    /** Written as handlers, registered in the constructor. */
    static final class OrderLines extends EventProjection {
        OrderLines() {
            name("OrderLines");
            create(OrderPlaced.class, OrderLine.class, e -> new OrderLine(e.orderId(), e.amount()));
            project(OrderCancelled.class, (e, session) -> session.deleted.add(e.orderId()));
        }
    }

    /** Written as one method. Its version is set, as its name is: the annotation is for a bare projection. */
    static final class Audit extends EventProjection {
        Audit() {
            name("Audit");
            version(2);
        }

        @Override
        public void apply(Session session, EventEnvelope<?> event) {
            switch (event.data()) {
                case OrderPlaced placed -> session.stored.add("placed " + placed.orderId());
                case OrderCancelled cancelled -> session.stored.add("cancelled " + cancelled.orderId());
                default -> { }
            }
        }
    }

    static final class OrderTotals extends MultiStreamProjection<OrderTotal, UUID> {
        OrderTotals() {
            identity(OrderPlaced.class, OrderPlaced::orderId);
        }

        @Override
        public OrderTotal evolve(OrderTotal snapshot, UUID id, EventEnvelope<?> event) {
            var total = snapshot != null ? snapshot : new OrderTotal();
            if (event.data() instanceof OrderPlaced placed) total.total += placed.amount();
            return total;
        }
    }

    /** A store's options: its projections and the daemon's settings. */
    static final class Projections extends ProjectionGraph {
        Projections() {
            super(new EventRegistry(), "plain-java");
        }

        @Override
        protected void onAddProjection(Object projection) {
        }
    }

    record Options(boolean auditAllowed) {}

    @ProjectionVersion(3)
    static final class Guarded implements JasperFxProjection, ValidatedProjection<Options> {
        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        }

        @Override
        public Class<Options> optionsType() { return Options.class; }

        @Override
        public List<String> validateConfiguration(Options options) {
            return options.auditAllowed() ? List.of() : List.of("Guarded needs auditing");
        }
    }

    @Test
    void an_event_projection_written_as_handlers() {
        var projection = new OrderLines();
        projection.assembleAndAssertValidity();
        var session = new Session();
        var order = UUID.randomUUID();

        projection.buildForInline().apply(session, List.of(
            StreamAction.start(order, Event.of(new OrderPlaced(order, 12.5)), Event.of(new OrderCancelled(order)))));

        assertEquals(List.of(new OrderLine(order, 12.5)), session.stored);
        assertEquals(List.of(order), session.deleted);
        assertEquals(List.of(OrderPlaced.class, OrderCancelled.class), projection.includedEventTypes());
        assertEquals(List.of(OrderLine.class), List.copyOf(projection.publishedTypes()));
        assertEquals(SubscriptionType.EVENT_PROJECTION, projection.type());
    }

    @Test
    void an_event_projection_written_as_one_method() {
        var projection = new Audit();
        projection.assembleAndAssertValidity();
        var session = new Session();
        var order = UUID.randomUUID();

        projection.apply(session, List.<EventEnvelope<?>>of(Event.of(new OrderPlaced(order, 1)), Event.of(new OrderCancelled(order))));

        assertEquals(List.of("placed " + order, "cancelled " + order), session.stored);
        assertEquals(2, projection.version());
        assertEquals("Audit:V2:All", projection.shardNames().get(0).identity());
    }

    @Test
    void an_event_projection_written_both_ways_or_neither_way_is_refused() {
        final class Neither extends EventProjection {
        }
        final class Both extends EventProjection {
            Both() {
                project(OrderPlaced.class, (e, session) -> { });
            }

            @Override
            public void apply(Session session, EventEnvelope<?> event) {
            }
        }

        assertThrows(InvalidProjectionException.class, () -> new Neither().assembleAndAssertValidity());
        assertThrows(InvalidProjectionException.class, () -> new Both().assembleAndAssertValidity());
    }

    @Test
    void a_store_registers_projections_and_reads_its_shards() {
        var projections = new Projections();
        var seen = new ArrayList<Object>();

        projections.add(new OrderTotals(), ProjectionLifecycle.INLINE);
        projections.add(new OrderLines(), ProjectionLifecycle.ASYNC, options -> options.batchSize(250));
        projections.add(new Audit(), ProjectionLifecycle.ASYNC);
        projections.addProjection(
            (operations, events) -> events.forEach(e -> seen.add(e.data())), ProjectionLifecycle.ASYNC, "Lambda", null);
        projections.assertValidity(new Options(true));

        assertEquals(
            List.of("OrderLines:All", "Audit:V2:All", "Lambda:All"),
            projections.registeredShardNames().stream().map(ShardName::identity).toList());
        assertEquals(250, projections.tryFindAsyncShard("OrderLines:All").options().batchSize());
        assertSame(projections.all().get(0), projections.tryFindAggregate(OrderTotal.class));
        assertEquals(List.of(OrderTotal.class, OrderLine.class), projections.allPublishedTypes());

        var placed = new OrderPlaced(UUID.randomUUID(), 3);
        projections.tryFindProjection("lambda").buildForInline()
            .apply(new Session(), List.of(StreamAction.start(placed.orderId(), Event.of(placed))));
        assertEquals(List.of(placed), seen);
    }

    @Test
    void a_projection_checks_itself_against_the_stores_options() {
        var projections = new Projections();
        projections.addProjection(new Guarded(), ProjectionLifecycle.ASYNC);

        var ex = assertThrows(InvalidProjectionException.class, () -> projections.assertValidity(new Options(false)));
        assertTrue(ex.getMessage().contains("Guarded needs auditing"));

        projections.assertValidity(new Options(true));
        assertEquals(List.of("Guarded:V3:All"), projections.registeredShardNames().stream().map(ShardName::identity).toList());
    }

    @Test
    void a_composite_runs_its_members_as_one_shard_and_a_rebuild_plan_reaches_them() {
        var composite = new CompositeProjection("Orders");
        composite.add(new OrderTotals());
        composite.add(new OrderLines(), 2);
        composite.options().deleteDataInTableOnTeardown("reporting.order_totals");

        var projections = new Projections();
        projections.add(composite, ProjectionLifecycle.ASYNC);
        projections.assertValidity(new Options(true));

        assertEquals(
            List.of("Orders:All", "OrderTotal:All", "OrderLines:All"),
            projections.registeredShardNames(true).stream().map(ShardName::identity).toList());
        assertEquals(2, composite.constituentShardNames().get(1).stageNumber());
        assertEquals("Orders", composite.constituentShardNames().get(1).compositeParentName());

        var plan = ProjectionTeardownPlan.of(composite);
        assertEquals(List.of(OrderTotal.class, OrderLine.class), plan.documentTypes());
        assertEquals(List.of("Orders", "OrderTotal", "OrderLines"), plan.deadLetterProjectionNames());
        assertEquals(
            List.of("mt_doc_ordertotal", "mt_doc_orderline", "reporting.order_totals"),
            plan.resolveTables(new ProjectionTableResolver() {
                @Override
                public String documentTableFor(Class<?> documentType) {
                    return "mt_doc_" + documentType.getSimpleName().toLowerCase(java.util.Locale.ROOT);
                }

                @Override
                public String naturalKeyTableFor(Class<?> aggregateType) {
                    throw new UnsupportedOperationException();
                }
            }));
    }
}
