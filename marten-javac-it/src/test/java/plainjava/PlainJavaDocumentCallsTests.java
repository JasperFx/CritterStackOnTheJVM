package plainjava;

import net.jasperfx.events.TenancyStyle;
import net.jasperfx.marten.DatabaseSchemaName;
import net.jasperfx.marten.DocumentAlias;
import net.jasperfx.marten.DocumentIdRequiredException;
import net.jasperfx.marten.DocumentMapping;
import net.jasperfx.marten.DocumentPolicy;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.MultiTenanted;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.SingleTenanted;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.test.InitialData;
import net.jasperfx.marten.test.StoreData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #36, the Java path: plain Java (javac, no Kotlin compiler) maps documents with the annotations and with policies
 * (a class and a lambda), writes them with the public session calls, keys one by a day, and resets the store to
 * its initial data with the test-support module.
 */
class PlainJavaDocumentCallsTests {
    private static final String SCHEMA = "plain_java_document_calls";
    private static final String ARCHIVE = "plain_java_document_calls_archive";
    private static DocumentStore store;

    /** A bean whose id the store assigns: the setter makes it settable. */
    @DocumentAlias("Orders")
    @MultiTenanted
    public static class Order {
        private UUID id;
        private String customer;
        public UUID getId() { return id; }
        public void setId(UUID id) { this.id = id; }
        public String getCustomer() { return customer; }
        public void setCustomer(String customer) { this.customer = customer; }
    }

    public record Line(UUID id, int quantity) {}

    @DatabaseSchemaName(ARCHIVE)
    public record Archived(String id, String text) {}

    @SingleTenanted
    public record Country(String id, String name) {}

    public record Day(LocalDate id, int orders) {}

    /** A policy as a class: every record keeps numeric revisions. */
    public static final class RevisionsForRecords implements DocumentPolicy {
        @Override
        public void apply(DocumentMapping.Builder<?> mapping) {
            if (mapping.getDocumentType().isRecord()) mapping.useNumericRevisions(true);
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
    static void buildTheStore() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists " + SCHEMA + " cascade"); // sql-gate: a constant
            statement.execute("drop schema if exists " + ARCHIVE + " cascade"); // sql-gate: a constant
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA)
            .allDocumentsAreMultiTenanted()
            .documentPolicy(new RevisionsForRecords())
            .forAllDocuments(mapping -> {
                if (mapping.getDocumentType() == Day.class) mapping.alias("days");
            })
            .registerDocumentType(Order.class)
            .document(Line.class, mapping -> mapping.singleTenanted())
            .buildStore();
    }

    @Test
    void annotations_and_policies_decide_a_mapping_and_the_types_own_settings_win() {
        DocumentMapping<Order> orders = store.mappingFor(Order.class);
        assertEquals(SCHEMA + ".mt_doc_orders", orders.getTableName().getQualifiedName());
        assertEquals(TenancyStyle.CONJOINED, orders.getTenancyStyle());
        assertFalse(orders.getUseNumericRevisions(), "the class policy is for records");

        DocumentMapping<Line> lines = store.mappingFor(Line.class);
        assertEquals(TenancyStyle.SINGLE, lines.getTenancyStyle(), "singleTenanted() in the options wins over the policy");
        assertTrue(lines.getUseNumericRevisions());

        // never registered: mapped at first use, by the same policies and its annotations
        assertEquals(ARCHIVE + ".mt_doc_plainjavadocumentcallstests_archived", store.mappingFor(Archived.class).getTableName().getQualifiedName());
        assertEquals(TenancyStyle.SINGLE, store.mappingFor(Country.class).getTenancyStyle(), "@SingleTenanted wins over the policy");
        assertEquals(SCHEMA + ".mt_doc_days", store.mappingFor(Day.class).getTableName().getQualifiedName());
        assertEquals(LocalDate.class, store.mappingFor(Day.class).getIdType());
        assertEquals(3, store.getOptions().getDocumentPolicies().size());
    }

    @Test
    void the_session_calls_take_any_mix_of_documents() {
        Order order = new Order();
        order.setCustomer("ada");
        Line line = new Line(UUID.randomUUID(), 2);
        LocalDate day = LocalDate.of(2026, 12, 23);

        try (DocumentSession session = store.lightweightSession("red")) {
            session.store(order, line, new Archived("a-1", "old"), new Day(day, 4));
            assertNotNull(order.getId(), "assigned at the call, through the setter");
            session.insert(List.of(new Country("NO", "Norway"), new Country("SE", "Sweden")));
            assertThrows(DocumentIdRequiredException.class, () -> session.store(new Line(null, 1)), "a record is never copied to give it an id");
            session.saveChanges();
        }

        try (DocumentSession session = store.lightweightSession("red")) {
            assertTrue(session.checkExists(Order.class, order.getId()));
            assertEquals(new Day(day, 4), session.load(Day.class, day));
            assertEquals(new Archived("a-1", "old"), session.load(Archived.class, "a-1"));

            session.update(new Line(line.id(), 5));
            session.delete(order);
            session.delete(Country.class, "SE");
            session.delete(Day.class, day);
            session.saveChanges();
        }

        try (QuerySession session = store.querySession("blue")) {
            assertEquals(new Line(line.id(), 5), session.load(Line.class, line.id()), "single-tenanted");
            assertEquals(List.of(new Country("NO", "Norway")), session.loadMany(Country.class, List.of("NO", "SE")));
            assertNull(session.load(Archived.class, "a-1"), "conjoined by the policy: it belongs to red");
        }
        try (QuerySession session = store.querySession("red")) {
            assertNull(session.load(Order.class, order.getId()));
            assertFalse(session.checkExists(Day.class, day));
        }
    }

    @Test
    void a_reset_empties_the_store_and_stores_the_initial_data_again() {
        InitialData countries = target -> {
            try (DocumentSession session = target.lightweightSession()) {
                session.store(new Country("DK", "Denmark"), new Country("FI", "Finland"));
                session.saveChanges();
            }
        };
        try (DocumentSession session = store.lightweightSession()) {
            session.store(new Country("IS", "Iceland"), new Line(UUID.randomUUID(), 1));
            session.saveChanges();
        }

        StoreData.resetAllData(store, countries);

        try (QuerySession session = store.querySession()) {
            assertEquals(List.of("DK", "FI"), session.loadMany(Country.class, List.of("DK", "FI", "IS")).stream().map(Country::id).sorted().toList());
        }
    }
}
