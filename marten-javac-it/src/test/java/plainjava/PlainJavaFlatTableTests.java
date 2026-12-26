package plainjava;

import net.jasperfx.events.StreamIdentity;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.EnumStorage;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.events.ConfiguresFlatTable;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.flattened.FlatTableProjection;
import net.jasperfx.projections.flattened.SchemaNameSource;
import net.jasperfx.weasel.DbObjectName;
import net.jasperfx.weasel.tables.Table;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * #50, the Java path of flat tables: plain Java (javac, no Kotlin compiler and no annotation processor) declares a
 * table by member paths and by functions, adds an index to it, and has the save that appends the events write its rows.
 */
class PlainJavaFlatTableTests {
    private static final String SCHEMA = "plain_java_flat_tables";

    enum Channel { WEB, SHOP }

    record Customer(String name, String city) {}

    record OrderPlaced(UUID orderId, Customer customer, BigDecimal amount, Channel channel) {}

    record LineAdded(UUID orderId, int quantity) {}

    record LineRemoved(UUID orderId, int quantity) {}

    record OrderCancelled(UUID orderId) {}

    static final class OrderTotals extends FlatTableProjection implements ConfiguresFlatTable {
        OrderTotals() {
            super("order_totals", SchemaNameSource.DOCUMENT_SCHEMA);
            table().addColumn("id", UUID.class).asPrimaryKey();
            table().addColumn("quantity", int.class).notNull();

            // by member path: the column is Marten's name for the member
            project(OrderPlaced.class, map -> {
                map.map("customer.name");
                map.map("customer.city", "ship_to");
                map.map("amount");
                map.map("channel");
                map.setValue("status", "it's open");
                map.setValue("quantity", 0);
                map.setValue("revision", 0);
            }, "orderId");

            // by function: the column's name, the value's type and a method reference; the row by a function too
            project(LineAdded.class, map -> {
                map.incrementBy("quantity", Integer.class, LineAdded::quantity);
                map.increment("revision");
            }, LineAdded::orderId);

            project(LineRemoved.class, map -> map.decrementBy("quantity"), "orderId");

            delete(OrderCancelled.class, OrderCancelled::orderId);
        }

        @Override
        public void configureTable(Table table) {
            table.addIndex("ix_order_totals_ship_to", "ship_to");
        }
    }

    private static PGSimpleDataSource dataSource() {
        boolean pg15 = "15".equals(System.getProperty("spike.pg"));
        String database = System.getenv("SPIKE_DATABASE") == null || System.getenv("SPIKE_DATABASE").isBlank() ? "spike" : System.getenv("SPIKE_DATABASE");
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://localhost:" + (pg15 ? 15433 : 15432) + "/" + database);
        ds.setUser("postgres");
        ds.setPassword("postgres");
        ds.setOptions("-c idle_in_transaction_session_timeout=60000");
        return ds;
    }

    @BeforeAll
    static void dropSchemas() throws SQLException {
        try (Connection c = dataSource().getConnection(); Statement s = c.createStatement()) {
            s.execute("drop schema if exists plain_java_flat_tables cascade");
            s.execute("drop schema if exists plain_java_flat_tables_keys cascade");
        }
    }

    @ParameterizedTest
    @EnumSource(StreamIdentity.class)
    void a_flat_table_is_written_by_the_save_that_appends_the_events(StreamIdentity identity) {
        String schema = SCHEMA + (identity == StreamIdentity.AS_GUID ? "" : "_keys");
        StoreOptions options = StoreOptions.builder(dataSource())
            .databaseSchemaName(schema)
            .duplicatedFieldEnumStorage(EnumStorage.AS_STRING)
            .events(e -> e.streamIdentity(identity))
            .projections(p -> p.add(new OrderTotals(), ProjectionLifecycle.INLINE))
            .build();
        try (DocumentStore store = DocumentStore.forOptions(options)) {
            store.getStorage().applyAllConfiguredChangesToDatabase();
            UUID first = UUID.randomUUID();
            UUID second = UUID.randomUUID();
            try (DocumentSession session = store.lightweightSession()) {
                Object[] events = {
                    new OrderPlaced(first, new Customer("Ann O'Hara", "Oslo"), new BigDecimal("12.50"), Channel.WEB),
                    new LineAdded(first, 3), new LineRemoved(first, 1),
                    new OrderPlaced(second, new Customer("Ben", null), BigDecimal.ONE, Channel.SHOP), new OrderCancelled(second)
                };
                if (identity == StreamIdentity.AS_GUID) session.getEvents().startStream(UUID.randomUUID(), events);
                else session.getEvents().startStream("orders", events);
                session.saveChanges();
            }
            try (QuerySession query = store.querySession()) {
                List<String> rows = query.query(String.class,
                    "select concat_ws('|', id, customer_name, ship_to, amount, channel, status, quantity, revision) from " + new DbObjectName(schema, "order_totals").sql); // sql-gate: a quoted identifier
                assertEquals(List.of(first + "|Ann O'Hara|Oslo|12.50|WEB|it's open|2|1"), rows);
            }
            store.getStorage().assertDatabaseMatchesConfiguration();
        }
    }
}
