package plainjava;

import net.jasperfx.events.TenancyStyle;
import net.jasperfx.marten.DocumentMapping;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.InvalidDocumentException;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.StoreSerializer;
import net.jasperfx.projections.Identity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #34, the Java path: plain Java (javac, no Kotlin compiler) registers document types and their mappings through
 * the builder, with a record, a bean, an annotated member and a strong-typed id, and loads them by id. The rows are
 * written here with `queueSqlCommand`, in the layout the mapping gives the table, which keeps this class a check of
 * that layout; the public calls from Java are `PlainJavaDocumentCallsTests` (#36).
 */
class PlainJavaDocumentTests {
    private static final String SCHEMA = "plain_java_documents";
    private static DocumentStore store;

    /** A record: its component `id` is the id. */
    public record Invoice(UUID id, String customer, int total) {}

    /** A bean: `getId()` is the id. */
    public static class Shipment {
        private String id;
        private String carrier;
        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getCarrier() { return carrier; }
        public void setCarrier(String carrier) { this.carrier = carrier; }
    }

    /** An id that is not called `id`. */
    public record Parcel(@Identity String trackingCode, int weight) {}

    /** A strong-typed id: a record wrapping one UUID. */
    public record AccountId(UUID value) {}
    public record Account(AccountId id, String owner) {}

    public record Nameless(String text) {}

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
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA)
            .registerDocumentType(Invoice.class)
            .document(Shipment.class, mapping -> mapping.alias("Shipments").multiTenanted())
            .document(Parcel.class, mapping -> mapping.useNumericRevisions(true))
            .registerDocumentType(Account.class)
            .buildStore();
        store.getStorage().applyAllConfiguredChangesToDatabase();
    }

    @Test
    void a_mapping_is_configured_through_the_builder_and_read_back() {
        List<DocumentMapping<?>> mappings = store.getOptions().getDocumentMappings();
        assertEquals(List.of(Invoice.class, Shipment.class, Parcel.class, Account.class), mappings.stream().map(DocumentMapping::getDocumentType).toList());

        DocumentMapping<Invoice> invoices = store.mappingFor(Invoice.class);
        assertEquals("plainjavadocumenttests_invoice", invoices.getAlias(), "a nested type's alias carries its declaring type's name");
        assertEquals("id", invoices.getIdMember());
        assertEquals(UUID.class, invoices.getIdType());
        assertEquals(TenancyStyle.SINGLE, invoices.getTenancyStyle());

        DocumentMapping<Shipment> shipments = store.mappingFor(Shipment.class);
        assertEquals(SCHEMA + ".mt_doc_shipments", shipments.getTableName().getQualifiedName());
        assertEquals(String.class, shipments.getIdType());
        assertEquals(TenancyStyle.CONJOINED, shipments.getTenancyStyle());

        DocumentMapping<Parcel> parcels = store.mappingFor(Parcel.class);
        assertEquals("trackingCode", parcels.getIdMember());
        assertTrue(parcels.getUseNumericRevisions());

        assertEquals(AccountId.class, store.mappingFor(Account.class).getIdType());
        assertThrows(InvalidDocumentException.class, () -> store.mappingFor(Nameless.class));
    }

    @Test
    void documents_are_loaded_by_id_from_the_tables_the_mappings_created() {
        UUID invoice = UUID.randomUUID();
        UUID account = UUID.randomUUID();
        Shipment shipment = new Shipment();
        shipment.setId("s-1");
        shipment.setCarrier("DHL");
        StoreSerializer json = store.getSerializer();
        try (DocumentSession session = store.lightweightSession("tenant-a")) {
            session.queueSqlCommand("insert into plain_java_documents.mt_doc_plainjavadocumenttests_invoice (id, data) values (?, ?::jsonb)",
                invoice, json.toJson(new Invoice(invoice, "ada", 12)));
            session.queueSqlCommand("insert into plain_java_documents.mt_doc_shipments (tenant_id, id, data) values (?, ?, ?::jsonb)",
                "tenant-a", "s-1", json.toJson(shipment));
            session.queueSqlCommand("insert into plain_java_documents.mt_doc_plainjavadocumenttests_parcel (id, data, mt_version) values (?, ?::jsonb, 1)",
                "p-1", json.toJson(new Parcel("p-1", 3)));
            session.queueSqlCommand("insert into plain_java_documents.mt_doc_plainjavadocumenttests_account (id, data) values (?, ?::jsonb)",
                account, json.toJson(new Account(new AccountId(account), "grace")));
            session.saveChanges();
        }

        try (QuerySession session = store.querySession("tenant-a")) {
            assertEquals(new Invoice(invoice, "ada", 12), session.load(Invoice.class, invoice));
            assertEquals("DHL", session.load(Shipment.class, "s-1").getCarrier());
            assertEquals(List.of(new Parcel("p-1", 3)), session.loadMany(Parcel.class, List.of("p-1", "p-2")));
            assertEquals(new Account(new AccountId(account), "grace"), session.load(Account.class, new AccountId(account)));
        }
        try (QuerySession session = store.querySession("tenant-b")) {
            assertNull(session.load(Shipment.class, "s-1"), "a conjoined document belongs to its tenant");
            assertEquals(new Invoice(invoice, "ada", 12), session.load(Invoice.class, invoice), "a single-tenanted one does not");
        }
    }
}
