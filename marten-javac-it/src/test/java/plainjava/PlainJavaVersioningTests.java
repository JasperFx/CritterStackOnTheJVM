package plainjava;

import net.jasperfx.marten.ConcurrencyChecks;
import net.jasperfx.marten.DocumentMapping;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.SessionOptions;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.UseOptimisticConcurrency;
import net.jasperfx.marten.Version;
import net.jasperfx.weasel.ConcurrencyException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #37, the Java path: plain Java (javac, no Kotlin compiler) maps a version member with {@code @Version} on a record
 * component, on a bean's field and by name, guards its writes with optimistic concurrency and numeric revisions, and
 * uses the calls that name a version or a revision.
 */
class PlainJavaVersioningTests {
    private static final String SCHEMA = "plain_java_versioning";
    private static DocumentStore store;

    /** Immutable: the version arrives through the canonical constructor at a load. */
    public record Contract(UUID id, String terms, @Version UUID version) {}

    /** A bean: the store sets the revision through the setter, at a load and after a save. */
    public static class Stock {
        private UUID id;
        private int onHand;
        @Version
        private long revision;
        public UUID getId() { return id; }
        public void setId(UUID id) { this.id = id; }
        public int getOnHand() { return onHand; }
        public void setOnHand(int onHand) { this.onHand = onHand; }
        public long getRevision() { return revision; }
        public void setRevision(long revision) { this.revision = revision; }
    }

    /** Nothing on the class: the mapping names the member. */
    public static class Parcel {
        public UUID id;
        public String carrier;
        public UUID etag;
    }

    /** Optimistic concurrency with no member: the session that loaded the document knows its version. */
    @UseOptimisticConcurrency
    public record Remark(UUID id, String text) {}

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
            .registerDocumentType(Contract.class)
            .registerDocumentType(Stock.class)
            .document(Parcel.class, mapping -> mapping.versionMember("etag"))
            .buildStore();
    }

    @Test
    void the_version_members_type_decides_the_mapping() {
        DocumentMapping<Contract> contracts = store.mappingFor(Contract.class);
        assertTrue(contracts.getUseOptimisticConcurrency());
        assertEquals("version", contracts.getVersionMember());

        DocumentMapping<Stock> stock = store.mappingFor(Stock.class);
        assertTrue(stock.getUseNumericRevisions());
        assertFalse(stock.getUseOptimisticConcurrency());
        assertEquals("revision", stock.getVersionMember());

        assertTrue(store.mappingFor(Parcel.class).getUseOptimisticConcurrency());
        assertEquals("etag", store.mappingFor(Parcel.class).getVersionMember());
        assertTrue(store.mappingFor(Remark.class).getUseOptimisticConcurrency(), "@UseOptimisticConcurrency, mapped at first use");
        assertNull(store.mappingFor(Remark.class).getVersionMember());
    }

    @Test
    void a_record_gets_its_version_through_the_constructor_and_a_stale_one_is_refused() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.store(new Contract(id, "first", null));
            session.saveChanges();
        }

        Contract mine;
        Contract theirs;
        try (QuerySession query = store.querySession()) {
            mine = query.load(Contract.class, id);
            theirs = query.load(Contract.class, id);
        }
        assertNotNull(mine.version(), "read from the mt_version column");

        try (DocumentSession session = store.lightweightSession()) {
            Contract revised = new Contract(id, "second", mine.version());
            session.store(revised);
            session.saveChanges();
            // a record is never changed: the session has the version that was stored
            assertNotEquals(mine.version(), session.versionFor(revised));
        }

        try (DocumentSession session = store.lightweightSession()) {
            session.store(new Contract(id, "stale", theirs.version()));
            ConcurrencyException refused = assertThrows(ConcurrencyException.class, session::saveChanges);
            assertSame(Contract.class, refused.getDocumentType());
            assertEquals(id, refused.getId());
        }

        try (QuerySession query = store.querySession()) {
            assertEquals("second", query.load(Contract.class, id).terms());
        }
    }

    @Test
    void a_bean_carries_its_revision_and_the_calls_that_name_one_take_it_from_the_caller() {
        Stock stock = new Stock();
        stock.setId(UUID.randomUUID());
        stock.setOnHand(5);

        try (DocumentSession session = store.lightweightSession()) {
            session.store(stock);
            session.saveChanges();
            assertEquals(1L, stock.getRevision(), "written back through the setter");

            stock.setOnHand(6);
            stock.setRevision(4);
            session.store(stock);
            session.saveChanges();
            assertEquals(4L, stock.getRevision(), "the member named the revision");

            session.updateRevision(stock, 9);
            session.saveChanges();
            assertEquals(9L, stock.getRevision());

            session.tryUpdateRevision(stock, 2);
            session.saveChanges();
            assertEquals(9L, stock.getRevision(), "left alone, and the save did not fail");

            session.updateRevision(stock, 9);
            assertThrows(ConcurrencyException.class, session::saveChanges);
        }

        try (QuerySession query = store.querySession()) {
            assertEquals(9L, query.load(Stock.class, stock.getId()).getRevision());
        }
    }

    @Test
    void a_member_named_in_the_mapping_and_the_expected_version_call() {
        Parcel parcel = new Parcel();
        parcel.id = UUID.randomUUID();
        parcel.carrier = "north";

        try (DocumentSession session = store.lightweightSession()) {
            session.store(parcel);
            session.saveChanges();
            assertNotNull(parcel.etag, "written back onto the public field");
            assertEquals(parcel.etag, session.versionFor(parcel));
        }

        UUID stored = parcel.etag;
        try (DocumentSession session = store.lightweightSession()) {
            Parcel other = new Parcel();
            other.id = parcel.id;
            other.carrier = "south";
            session.updateExpectedVersion(other, stored);
            session.saveChanges();

            Parcel behind = new Parcel();
            behind.id = parcel.id;
            behind.carrier = "east";
            session.updateExpectedVersion(behind, stored);
            assertThrows(ConcurrencyException.class, session::saveChanges);
        }

        SessionOptions unchecked = SessionOptions.builder().concurrencyChecks(ConcurrencyChecks.DISABLED).build();
        try (DocumentSession session = store.openSession(unchecked)) {
            Parcel overwrite = new Parcel();
            overwrite.id = parcel.id;
            overwrite.carrier = "west";
            overwrite.etag = stored;
            session.store(overwrite);
            session.saveChanges();
        }

        try (QuerySession query = store.querySession()) {
            assertEquals("west", query.load(Parcel.class, parcel.id).carrier);
        }
    }

    @Test
    void every_document_can_be_made_optimistically_concurrent_by_a_policy() {
        StoreOptions options = StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA)
            .allDocumentsEnforceOptimisticConcurrency()
            .registerDocumentType(Stock.class)
            .registerDocumentType(PlainJavaDocumentCallsTests.Line.class)
            .build();

        boolean line = false;
        boolean stock = false;
        for (DocumentMapping<?> mapping : options.getDocumentMappings()) {
            if (mapping.getDocumentType() == PlainJavaDocumentCallsTests.Line.class) line = mapping.getUseOptimisticConcurrency();
            if (mapping.getDocumentType() == Stock.class) stock = mapping.getUseNumericRevisions() && !mapping.getUseOptimisticConcurrency();
        }
        assertTrue(line);
        assertTrue(stock, "a long version member keeps numeric revisions");
    }
}
