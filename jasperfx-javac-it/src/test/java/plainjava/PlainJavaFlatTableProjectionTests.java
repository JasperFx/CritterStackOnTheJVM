package plainjava;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.MessageSink;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.StreamIdentity;
import net.jasperfx.events.daemon.ProjectionStorage;
import net.jasperfx.projections.ProjectionGraph;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.ProjectionTeardownPlan;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.flattened.ColumnMap;
import net.jasperfx.projections.flattened.FlatTable;
import net.jasperfx.projections.flattened.FlatTableColumn;
import net.jasperfx.projections.flattened.FlatTableOperations;
import net.jasperfx.projections.flattened.FlatTableProjection;
import net.jasperfx.projections.flattened.FlatTableStatement;
import net.jasperfx.projections.flattened.SchemaNameSource;
import net.jasperfx.projections.flattened.StatementMap;
import org.junit.jupiter.api.Test;

/**
 * Issue #29: a flat table projection declared in plain Java, compiled by javac alone. A member is named by a
 * path of declared names or read by a function; there is no member expression and no annotation processor.
 */
class PlainJavaFlatTableProjectionTests {
    public record Customer(String name, String city) {}

    public record OrderPlaced(UUID orderId, Customer customer, BigDecimal amount) {}

    public record LineAdded(UUID orderId, int quantity) {}

    public record LineRemoved(UUID orderId, int quantity) {}

    public record OrderCancelled(UUID orderId) {}

    static final class OrderTotals extends FlatTableProjection {
        OrderTotals() {
            super("order_totals", SchemaNameSource.DOCUMENT_SCHEMA);
            table().addColumn("id", UUID.class).asPrimaryKey();
            table().addColumn("quantity", int.class).notNull();

            // by member path: the column is Marten's name for the member
            project(OrderPlaced.class, map -> {
                map.map("customer.name");
                map.map("customer.city", "ship_to");
                map.map("amount");
                map.setValue("status", "open");
                map.setValue("quantity", 0);
                map.setValue("revision", 0);
            });

            // by function: the column's name, the value's type and a method reference; the row by a function too
            project(LineAdded.class, map -> {
                map.incrementBy("quantity", Integer.class, LineAdded::quantity);
                map.increment("revision");
            }, LineAdded::orderId);

            project(LineRemoved.class, map -> map.decrementBy("quantity"), "orderId");

            delete(OrderCancelled.class, OrderCancelled::orderId);
        }
    }

    /** A store's session, which takes the statements into its unit of work. */
    static final class Session implements StorageOperations, FlatTableOperations {
        final List<String> queued = new ArrayList<>();

        @Override
        public void queueFlatTableStatement(FlatTable table, Class<?> eventType, FlatTableStatement statement) {
            switch (statement) {
                case FlatTableStatement.Upsert upsert ->
                    queued.add("call " + table.schema() + "." + upsert.functionName() + " " + upsert.parameterValues());
                case FlatTableStatement.Delete delete ->
                    queued.add("remove " + table.qualifiedName() + " row " + delete.primaryKeyColumn() + " "
                        + delete.primaryKeyValue());
            }
        }

        @Override
        public <S, ID> ProjectionStorage<S, ID> fetchProjectionStorage(Class<S> documentType, String tenantId) {
            throw new UnsupportedOperationException();
        }

        @Override public boolean enableSideEffectsOnInlineProjections() { return false; }
        @Override public MessageSink messageSink() { throw new UnsupportedOperationException(); }
        @Override public <T> T load(Class<T> type, Object id) { return null; }
        @Override public void close() { }
    }

    static final class Projections extends ProjectionGraph {
        Projections() {
            super(new EventRegistry(), "plain-java");
        }

        @Override
        protected void onAddProjection(Object projection) {
        }
    }

    @Test
    void the_table_and_its_functions_are_named_as_marten_names_them() {
        var projection = new OrderTotals();
        projection.assembleAndAssertValidity();

        assertEquals(
            List.of("id", "quantity", "customer_name", "ship_to", "amount", "status", "revision"),
            projection.table().columns().stream().map(FlatTableColumn::name).toList());
        assertSame(BigDecimal.class, projection.table().columnFor("amount").valueType());

        var placed = (StatementMap<?>) projection.handlerFor(OrderPlaced.class);
        assertEquals("mt_upsert_order_totals_plainjavaflattableprojectiontests_orderplaced", placed.functionName());
        // the event type that writes every column makes the row; one that writes some of them only updates it
        assertFalse(placed.isPartialMapping());
        assertTrue(((StatementMap<?>) projection.handlerFor(LineRemoved.class)).isPartialMapping());
        assertEquals(new ColumnMap.SetString("status", "open"), placed.columnMaps().get(3));
    }

    @Test
    void a_save_hands_the_session_one_statement_per_event() {
        var projection = new OrderTotals();
        projection.configureForStore("sales", "events", StreamIdentity.AS_GUID);
        var session = new Session();
        var order = UUID.randomUUID();

        projection.buildForInline().apply(session, List.of(StreamAction.start(order,
            Event.of(new OrderPlaced(order, new Customer("Ada", "Austin"), new BigDecimal("12.50"))).streamId(order),
            Event.of(new LineAdded(order, 3)).streamId(order),
            Event.of(new LineRemoved(order, 1)).streamId(order),
            Event.of(new OrderCancelled(order)).streamId(order))));

        var prefix = "call sales.mt_upsert_order_totals_plainjavaflattableprojectiontests_";
        assertEquals(
            List.of(
                prefix + "orderplaced [" + order + ", Ada, Austin, 12.50]",
                prefix + "lineadded [" + order + ", 3]",
                prefix + "lineremoved [" + order + ", 1]",
                "remove sales.order_totals row id " + order),
            session.queued);
    }

    @Test
    void it_is_registered_like_any_projection_and_a_rebuild_empties_its_table() {
        var projection = new OrderTotals();
        var projections = new Projections();
        projections.add(projection, ProjectionLifecycle.ASYNC);
        projections.assertValidity(new Object());
        projection.configureForStore("sales", "events", StreamIdentity.AS_GUID);

        assertEquals(
            List.of("OrderTotals:All"),
            projections.registeredShardNames().stream().map(ShardName::identity).toList());
        assertEquals(List.of("sales.order_totals"), ProjectionTeardownPlan.of(projection).tables());

        var page = List.<EventEnvelope<?>>of(Event.of(new OrderCancelled(UUID.randomUUID())));
        var session = new Session();
        projection.apply(session, page);
        assertEquals(1, session.queued.size());
    }
}
