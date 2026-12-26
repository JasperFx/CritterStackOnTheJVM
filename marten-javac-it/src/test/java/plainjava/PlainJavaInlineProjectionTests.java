package plainjava;

import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StreamIdentity;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.grouping.AggregateGrouper;
import net.jasperfx.events.grouping.EventGrouping;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.events.EventProjection;
import net.jasperfx.marten.events.ProjectionOperations;
import net.jasperfx.projections.InvalidProjectionException;
import net.jasperfx.projections.JasperFxProjection;
import net.jasperfx.projections.MultiStreamProjection;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.ProjectionSession;
import net.jasperfx.weasel.DbObjectName;
import net.jasperfx.weasel.tables.Table;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * #50, the Java path: plain Java (javac, no Kotlin compiler and no annotation processor) writes a multi-stream
 * projection with identities, a fan-out, a delete event and a grouping that queries, an event projection as
 * handlers and as one `apply`, with its enrichment and a table of its own, and a hand-written projection, and runs
 * them all in the save that appends the events.
 */
class PlainJavaInlineProjectionTests {
    private static final String SCHEMA = "plain_java_projections";

    record Sold(String customer, String product, int amount) {}

    record Shared(List<String> customers, int amount) {}

    record Line(String customer, int amount) {}

    record Invoiced(List<Line> lines) {}

    record CustomerLeft(String customer) {}

    /** Mutable, so that an enrichment can put on it what the projection needs. */
    public static class Returned {
        public String customer;
        public Integer totalBefore;

        public Returned() {}

        Returned(String customer) {
            this.customer = customer;
        }
    }

    record ProductRecalled(String product) {}

    public static class CustomerSales {
        public String id;
        public int total;
        public List<String> products = new ArrayList<>();
        public List<String> recalled = new ArrayList<>();
    }

    /** One document per customer over every stream. */
    static class CustomerSalesProjection extends MultiStreamProjection<CustomerSales, String> {
        CustomerSalesProjection() {
            identity(Sold.class, Sold::customer);
            identities(Shared.class, Shared::customers);
            identity(Line.class, Line::customer);
            fanOut(Invoiced.class, Invoiced::lines, net.jasperfx.events.grouping.FanoutMode.BEFORE_GROUPING);
            identity(CustomerLeft.class, CustomerLeft::customer);
            deleteEvent(CustomerLeft.class);
            customGrouping(new RecalledProducts());
        }

        @Override
        public CustomerSales evolve(CustomerSales snapshot, String id, EventEnvelope<?> event) {
            CustomerSales sales = snapshot != null ? snapshot : new CustomerSales();
            Object data = event.data();
            if (data instanceof Sold sold) {
                sales.total += sold.amount();
                sales.products.add(sold.product());
            } else if (data instanceof Shared shared) {
                sales.total += shared.amount();
            } else if (data instanceof Line line) {
                sales.total += line.amount();
            } else if (data instanceof ProductRecalled recalled) {
                sales.recalled.add(recalled.product());
            }
            return sales;
        }
    }

    /** The customers of a product are found by a query on the session the grouper is handed. */
    static class RecalledProducts implements AggregateGrouper<String> {
        @Override
        public void group(ProjectionSession session, List<EventEnvelope<?>> events, EventGrouping<String> grouping) {
            for (EventEnvelope<?> event : events) {
                if (!(event.data() instanceof ProductRecalled recalled)) continue;
                List<CustomerSales> buyers = ((QuerySession) session)
                    .query(CustomerSales.class, "where jsonb_exists(d.data -> 'products', ?)", recalled.product());
                for (CustomerSales buyer : buyers) grouping.addEvent(buyer.id, event);
            }
        }
    }

    public static class Receipt {
        public UUID id;
        public String text;
    }

    /** Handlers by event class, and a table the projection brings with it. */
    static class ReceiptProjection extends EventProjection {
        private final DbObjectName counts;

        ReceiptProjection(String schema) {
            counts = new DbObjectName(schema, "sale_counts");
            Table table = new Table(counts);
            table.addColumn("customer", "varchar").asPrimaryKey();
            table.addColumn("sales", "integer").notNull();
            getSchemaObjects().add(table);

            projectEvent(Sold.class, (e, operations) -> {
                operations.store(receipt(e.id(), e.data().customer() + " bought " + e.data().product()));
                operations.queueSqlCommand(
                    "insert into " + counts.sql + " as c (customer, sales) values (?, 1) on conflict (customer) do update set sales = c.sales + 1", // sql-gate: the projection's own table, a quoted identifier; the value is bound
                    e.data().customer());
            });
            createFromEvent(CustomerLeft.class, Receipt.class, e -> receipt(e.id(), e.data().customer() + " left"));
        }

        private static Receipt receipt(UUID id, String text) {
            Receipt receipt = new Receipt();
            receipt.id = id;
            receipt.text = text;
            return receipt;
        }
    }

    public static class LastReturn {
        public String id;
        public String customer;
        public Integer totalBefore;
    }

    /** One `apply`, after an enrichment that loads for the whole save and keeps what it found on the events. */
    static class LastReturnProjection extends EventProjection {
        LastReturnProjection() {
            registerPublishedType(LastReturn.class);
        }

        @Override
        public void enrichEvents(ProjectionSession session, List<EventEnvelope<?>> events) {
            for (EventEnvelope<?> event : events) {
                if (!(event.data() instanceof Returned returned)) continue;
                CustomerSales sales = session.load(CustomerSales.class, returned.customer);
                returned.totalBefore = sales == null ? null : sales.total;
            }
        }

        @Override
        public void apply(ProjectionOperations operations, EventEnvelope<?> event) {
            if (!(event.data() instanceof Returned returned)) return;
            LastReturn last = new LastReturn();
            last.id = "last";
            last.customer = returned.customer;
            last.totalBefore = returned.totalBefore;
            operations.store(last);
        }
    }

    static class HandWritten implements JasperFxProjection {
        final List<String> seen = new ArrayList<>();

        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
            for (EventEnvelope<?> event : events) seen.add(event.eventTypeName());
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
            s.execute("drop schema if exists plain_java_projections_as_guid cascade");
            s.execute("drop schema if exists plain_java_projections_as_string cascade");
        }
    }

    private static void append(DocumentSession session, StreamIdentity identity, UUID stream, Object... events) {
        if (identity == StreamIdentity.AS_GUID) session.getEvents().append(stream, events);
        else session.getEvents().append(stream.toString(), events);
    }

    @ParameterizedTest
    @EnumSource(StreamIdentity.class)
    void every_kind_of_projection_runs_in_the_save(StreamIdentity identity) {
        String schema = SCHEMA + "_" + identity.name().toLowerCase(java.util.Locale.ROOT);
        HandWritten handWritten = new HandWritten();
        StoreOptions options = StoreOptions.builder(dataSource())
            .databaseSchemaName(schema)
            .events(e -> e.streamIdentity(identity))
            .projections(p -> {
                p.add(new CustomerSalesProjection(), ProjectionLifecycle.INLINE);
                p.add(new ReceiptProjection(schema), ProjectionLifecycle.INLINE);
                p.add(new LastReturnProjection(), ProjectionLifecycle.INLINE);
                p.addProjection(handWritten, ProjectionLifecycle.INLINE, "HandWritten");
            })
            .build();

        try (DocumentStore store = DocumentStore.forOptions(options)) {
            UUID one = UUID.randomUUID();
            UUID two = UUID.randomUUID();
            try (DocumentSession session = store.lightweightSession()) {
                append(session, identity, one, new Sold("ann", "tea", 3), new Sold("ben", "tea", 4));
                append(session, identity, two, new Sold("ann", "jam", 5), new Shared(List.of("ann", "ben", "cat"), 1));
                session.saveChanges();

                append(session, identity, one, new Invoiced(List.of(new Line("cat", 7), new Line("cat", 7), new Line("dan", 8))));
                append(session, identity, two, new ProductRecalled("tea"), new CustomerLeft("dan"), new Sold("cat", "jam", 1), new Returned("ann"));
                session.saveChanges();
            }

            try (QuerySession query = store.querySession()) {
                CustomerSales ann = query.load(CustomerSales.class, "ann");
                assertEquals(9, ann.total);
                assertEquals(List.of("tea", "jam"), ann.products);
                assertEquals(List.of("tea"), ann.recalled);
                assertEquals(List.of("tea"), query.load(CustomerSales.class, "ben").recalled);
                assertEquals(16, query.load(CustomerSales.class, "cat").total);
                assertNull(query.load(CustomerSales.class, "dan"));

                assertEquals(4, query.query(Receipt.class, "where d.data ->> 'text' like ?", "%bought%").size());
                assertEquals(1, query.query(Receipt.class, "where d.data ->> 'text' = ?", "dan left").size());
                assertEquals(List.of(2), query.query(Integer.class, "select sales from " + new DbObjectName(schema, "sale_counts").sql + " where customer = ?", "ann")); // sql-gate: a quoted identifier; the value is bound

                LastReturn last = query.load(LastReturn.class, "last");
                assertEquals("ann", last.customer);
                assertEquals(9, last.totalBefore);
            }
            assertEquals(9, handWritten.seen.size());
            assertNotNull(store.getOptions().getProjections().tryFindProjection("HandWritten"));
        }
    }

    static class NoRules extends EventProjection {}

    @Test
    void a_projection_with_nothing_to_do_is_refused_when_the_options_are_built() {
        assertThrows(InvalidProjectionException.class, () -> StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA + "_refused")
            .projections(p -> p.add(new NoRules(), ProjectionLifecycle.INLINE))
            .build());
    }
}
