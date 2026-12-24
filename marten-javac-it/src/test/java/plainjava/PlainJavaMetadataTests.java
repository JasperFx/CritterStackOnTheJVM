package plainjava;

import net.jasperfx.marten.CausationIdMetadata;
import net.jasperfx.marten.CorrelationIdMetadata;
import net.jasperfx.marten.CreatedAtMetadata;
import net.jasperfx.marten.DeleteStyle;
import net.jasperfx.marten.DocumentMapping;
import net.jasperfx.marten.DocumentMetadata;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.HeadersMetadata;
import net.jasperfx.marten.LastModifiedByMetadata;
import net.jasperfx.marten.LastModifiedMetadata;
import net.jasperfx.marten.MetadataColumn;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.SoftDeleted;
import net.jasperfx.marten.SoftDeletedAtMetadata;
import net.jasperfx.marten.SoftDeletedMetadata;
import net.jasperfx.marten.StoreOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #37, the Java path: plain Java (javac, no Kotlin compiler) maps metadata members with annotations on a bean's
 * fields and on record components, soft-deletes with an annotation and with the mapping, stores a sealed interface
 * and its records in one table, and reads a document's metadata.
 */
class PlainJavaMetadataTests {
    private static final String SCHEMA = "plain_java_metadata";
    private static final String CARD = "plain_java_metadata_tests___card_payment";
    private static DocumentStore store;

    /** A bean: the store sets each annotated member through its setter, before a write and at a load. */
    public static class Ticket {
        private UUID id;
        private String title;
        @CorrelationIdMetadata private String correlationId;
        @CausationIdMetadata private String causationId;
        @LastModifiedByMetadata private String lastModifiedBy;
        @HeadersMetadata private Map<String, Object> headers;
        @LastModifiedMetadata private Instant lastModified;
        @CreatedAtMetadata private Instant createdAt;
        public UUID getId() { return id; }
        public void setId(UUID id) { this.id = id; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getCorrelationId() { return correlationId; }
        public void setCorrelationId(String correlationId) { this.correlationId = correlationId; }
        public String getCausationId() { return causationId; }
        public void setCausationId(String causationId) { this.causationId = causationId; }
        public String getLastModifiedBy() { return lastModifiedBy; }
        public void setLastModifiedBy(String lastModifiedBy) { this.lastModifiedBy = lastModifiedBy; }
        public Map<String, Object> getHeaders() { return headers; }
        public void setHeaders(Map<String, Object> headers) { this.headers = headers; }
        public Instant getLastModified() { return lastModified; }
        public void setLastModified(Instant lastModified) { this.lastModified = lastModified; }
        public Instant getCreatedAt() { return createdAt; }
        public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    }

    /** A soft-deleted record: its deletion arrives through the canonical constructor at a load. */
    @SoftDeleted(indexed = true)
    public record Voucher(UUID id, String code, @SoftDeletedMetadata boolean deleted, @SoftDeletedAtMetadata Instant deletedAt) {}

    /** Soft-deleted by the mapping, with public fields. */
    public static class Note {
        public UUID id;
        public String text;
    }

    /** A sealed interface and the records it permits, in one table. */
    public sealed interface Payment permits CardPayment, CashPayment {
        UUID id();
        int amount();
    }
    public record CardPayment(UUID id, int amount, String lastFour) implements Payment {}
    public record CashPayment(UUID id, int amount) implements Payment {}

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
            .registerDocumentType(Ticket.class)
            .registerDocumentType(Voucher.class)
            .document(Note.class, mapping -> mapping.softDeleted().metadata(metadata -> metadata.lastModifiedBy().enabled(true)))
            .document(Payment.class, DocumentMapping.Builder::addSubClassHierarchy)
            .buildStore();
    }

    @Test
    void annotations_and_the_mapping_decide_the_columns() {
        DocumentMapping<Ticket> tickets = store.mappingFor(Ticket.class);
        assertTrue(tickets.hasMetadata(MetadataColumn.CORRELATION_ID));
        assertTrue(tickets.hasMetadata(MetadataColumn.HEADERS));
        assertEquals("createdAt", tickets.metadataMember(MetadataColumn.CREATED_AT));
        assertEquals(DeleteStyle.REMOVE, tickets.getDeleteStyle());

        DocumentMapping<Voucher> vouchers = store.mappingFor(Voucher.class);
        assertEquals(DeleteStyle.SOFT_DELETE, vouchers.getDeleteStyle());
        assertTrue(vouchers.getDeletedAtIndexed());
        assertEquals("deleted", vouchers.metadataMember(MetadataColumn.SOFT_DELETED));

        DocumentMapping<Note> notes = store.mappingFor(Note.class);
        assertEquals(DeleteStyle.SOFT_DELETE, notes.getDeleteStyle());
        assertTrue(notes.hasMetadata(MetadataColumn.LAST_MODIFIED_BY));
        assertFalse(notes.hasMetadata(MetadataColumn.CORRELATION_ID), "opt-in");

        DocumentMapping<Payment> payments = store.mappingFor(Payment.class);
        assertTrue(payments.isHierarchy());
        // Marten's alias of a nested type: the declaring class, the type, and the camel case split
        assertEquals(CARD, payments.aliasFor(CardPayment.class));
        assertEquals(CashPayment.class, payments.typeFor("plain_java_metadata_tests___cash_payment"));
    }

    @Test
    void a_bean_carries_the_sessions_metadata() {
        Ticket ticket = new Ticket();
        ticket.setId(UUID.randomUUID());
        ticket.setTitle("printer on fire");
        ticket.setCorrelationId("stale");

        try (DocumentSession session = store.lightweightSession()) {
            session.setCorrelationId("trace-1");
            session.setCausationId("cause-1");
            session.setLastModifiedBy("alice");
            session.setHeader("region", "eu");
            session.store(ticket);
            session.saveChanges();
        }
        assertEquals("trace-1", ticket.getCorrelationId(), "the session wins over what the document carried");

        try (QuerySession query = store.querySession()) {
            Ticket loaded = query.load(Ticket.class, ticket.getId());
            assertEquals("trace-1", loaded.getCorrelationId());
            assertEquals("cause-1", loaded.getCausationId());
            assertEquals("alice", loaded.getLastModifiedBy());
            assertEquals(Map.of("region", "eu"), loaded.getHeaders());
            assertNotNull(loaded.getLastModified());
            assertNotNull(loaded.getCreatedAt());

            DocumentMetadata metadata = query.metadataFor(loaded);
            assertNotNull(metadata);
            assertEquals(loaded.getCreatedAt(), metadata.getCreatedAt());
            assertEquals(loaded.getLastModified(), metadata.getLastModified());
            assertEquals("alice", metadata.getLastModifiedBy());
            assertEquals(Map.of("region", "eu"), metadata.getHeaders());
            assertEquals(Ticket.class.getName(), metadata.getDotNetType());
            assertNotNull(metadata.getCurrentVersion());
            assertFalse(metadata.getDeleted());
        }
    }

    @Test
    void a_record_is_soft_deleted_brought_back_and_hard_deleted() {
        Voucher voucher = new Voucher(UUID.randomUUID(), "SPRING", false, null);
        try (DocumentSession session = store.lightweightSession()) {
            session.store(voucher);
            session.saveChanges();
        }

        try (DocumentSession session = store.lightweightSession()) {
            session.delete(voucher);
            session.saveChanges();
        }
        try (QuerySession query = store.querySession()) {
            Voucher loaded = query.load(Voucher.class, voucher.id());
            assertTrue(loaded.deleted(), "the row is still there, marked");
            assertNotNull(loaded.deletedAt());
            assertEquals(loaded.deletedAt(), query.metadataFor(voucher).getDeletedAt());
        }

        try (DocumentSession session = store.lightweightSession()) {
            session.store(voucher);
            session.saveChanges();
        }
        try (QuerySession query = store.querySession()) {
            Voucher loaded = query.load(Voucher.class, voucher.id());
            assertFalse(loaded.deleted(), "storing it again brings it back");
            assertNull(loaded.deletedAt());
        }

        try (DocumentSession session = store.lightweightSession()) {
            session.hardDelete(Voucher.class, voucher.id());
            session.saveChanges();
        }
        try (QuerySession query = store.querySession()) {
            assertNull(query.load(Voucher.class, voucher.id()));
            assertNull(query.metadataFor(voucher));
        }
    }

    @Test
    void the_mapping_soft_deletes_a_type_with_no_member() {
        Note note = new Note();
        note.id = UUID.randomUUID();
        note.text = "remember";
        try (DocumentSession session = store.lightweightSession()) {
            session.setLastModifiedBy("bob");
            session.store(note);
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession()) {
            session.delete(Note.class, note.id);
            session.saveChanges();
        }

        try (QuerySession query = store.querySession()) {
            DocumentMetadata metadata = query.metadataFor(note);
            assertTrue(metadata.getDeleted());
            assertEquals("bob", metadata.getLastModifiedBy());
        }
        try (DocumentSession session = store.lightweightSession()) {
            session.hardDelete(note);
            session.saveChanges();
        }
        try (QuerySession query = store.querySession()) {
            assertNull(query.metadataFor(note));
        }
    }

    @Test
    void a_sealed_interface_and_its_records_share_one_table() {
        CardPayment card = new CardPayment(UUID.randomUUID(), 40, "4242");
        CashPayment cash = new CashPayment(UUID.randomUUID(), 15);
        try (DocumentSession session = store.lightweightSession()) {
            session.store(card, cash);
            session.saveChanges();
        }

        try (QuerySession query = store.querySession()) {
            Payment loaded = query.load(Payment.class, card.id());
            assertEquals("4242", assertInstanceOf(CardPayment.class, loaded).lastFour());
            assertEquals(15, query.load(CashPayment.class, cash.id()).amount());
            assertNull(query.load(CashPayment.class, card.id()), "a card's id is not a cash payment's");

            List<Payment> both = query.loadMany(Payment.class, List.of(card.id(), cash.id()));
            assertEquals(2, both.size());
            assertEquals(CARD, query.metadataFor(card).getDocumentType());
        }

        try (DocumentSession session = store.lightweightSession()) {
            session.delete(card);
            session.delete(CashPayment.class, cash.id());
            session.saveChanges();
        }
        try (QuerySession query = store.querySession()) {
            assertNull(query.load(Payment.class, card.id()));
            assertNull(query.load(Payment.class, cash.id()));
        }
    }

    @Test
    void policies_soft_delete_every_document_and_drop_the_informational_columns() {
        StoreOptions options = StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA)
            .allDocumentsSoftDeleted()
            .disableInformationalFields()
            .registerDocumentType(Ticket.class)
            .registerDocumentType(PlainJavaDocumentCallsTests.Line.class)
            .build();

        for (DocumentMapping<?> mapping : options.getDocumentMappings()) {
            assertEquals(DeleteStyle.SOFT_DELETE, mapping.getDeleteStyle(), mapping.getDocumentType().getName());
            assertFalse(mapping.hasMetadata(MetadataColumn.DOTNET_TYPE), mapping.getDocumentType().getName());
        }
    }
}
