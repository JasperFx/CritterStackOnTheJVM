package plainjava;

import net.jasperfx.marten.BulkInsertMode;
import net.jasperfx.marten.DocumentIdRequiredException;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.Version;
import net.jasperfx.weasel.DocumentAlreadyExistsException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #40, the Java path: plain Java (javac, no Kotlin compiler) bulk-inserts through {@code DocumentStore.bulkInsert}.
 * Every form the Kotlin defaults give is an overload Java can call; a bean, a record and a list of several types go
 * in; the four modes are the constants of {@code BulkInsertMode}.
 */
class PlainJavaBulkInsertTests {
    private static final String SCHEMA = "plain_java_bulk_insert";
    private static DocumentStore store;

    /** A bean with a version member. */
    public static class Pallet {
        private UUID id;
        private String label;
        @Version
        private UUID version;
        public Pallet() { }
        public Pallet(UUID id, String label) { this.id = id; this.label = label; }
        public UUID getId() { return id; }
        public void setId(UUID id) { this.id = id; }
        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
        public UUID getVersion() { return version; }
        public void setVersion(UUID version) { this.version = version; }
    }

    /** Immutable: the store cannot give it an id. */
    public record Label(UUID id, String code) {}

    /** An {@code int} id, from a HiLo sequence. */
    public static class Slot {
        public int id;
        public String aisle;
        public Slot() { }
        public Slot(String aisle) { this.aisle = aisle; }
    }

    /** Stored for a tenant. */
    public static class Bay {
        public UUID id;
        public String name;
        public Bay() { }
        public Bay(UUID id, String name) { this.id = id; this.name = name; }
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
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA)
            .registerDocumentType(Pallet.class)
            .registerDocumentType(Label.class)
            .registerDocumentType(Slot.class)
            .document(Bay.class, mapping -> mapping.multiTenanted())
            .buildStore();
        store.getStorage().applyAllConfiguredChangesToDatabase();
    }

    private static long rows(String table) throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement();
             ResultSet rs = statement.executeQuery("select count(*) from " + SCHEMA + "." + table)) { // sql-gate: constants of this test
            rs.next();
            return rs.getLong(1);
        }
    }

    private static <T> T load(Class<T> type, Object id) {
        try (QuerySession query = store.querySession()) {
            return query.load(type, id);
        }
    }

    @Test
    void every_form_is_an_overload_java_can_call() throws SQLException {
        long before = rows("mt_doc_plainjavabulkinserttests_bay");
        List<Bay> bays = new ArrayList<>();
        for (int i = 0; i < 6; i++) bays.add(new Bay(null, "bay " + i));

        store.bulkInsert(bays.subList(0, 1));
        store.bulkInsert(bays.subList(1, 2), BulkInsertMode.IGNORE_DUPLICATES);
        store.bulkInsert(bays.subList(2, 3), BulkInsertMode.OVERWRITE_EXISTING, 500);
        store.bulkInsert("north", bays.subList(3, 4));
        store.bulkInsert("north", bays.subList(4, 5), BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES);
        store.bulkInsert("north", bays.subList(5, 6), BulkInsertMode.INSERTS_ONLY, 1);

        assertEquals(before + 6, rows("mt_doc_plainjavabulkinserttests_bay"));
        for (Bay bay : bays) assertNotNull(bay.id, "the store assigned the id");
        try (QuerySession north = store.querySession("north")) {
            assertEquals("bay 5", north.load(Bay.class, bays.get(5).id).name);
            assertNull(north.load(Bay.class, bays.get(0).id), "the first three went to the default tenant");
        }
        assertEquals(1000, DocumentStore.DEFAULT_BULK_INSERT_BATCH_SIZE);
    }

    @Test
    void a_bean_gets_its_id_and_after_the_call_its_version() {
        Pallet pallet = new Pallet(null, "fragile");

        store.bulkInsert(List.of(pallet));

        assertNotNull(pallet.getId());
        assertNotNull(pallet.getVersion());
        Pallet loaded = load(Pallet.class, pallet.getId());
        assertEquals("fragile", loaded.getLabel());
        assertEquals(pallet.getVersion(), loaded.getVersion());
    }

    @Test
    void a_record_goes_in_with_its_id_and_is_refused_without_one() {
        Label label = new Label(UUID.randomUUID(), "A-1");

        store.bulkInsert(List.of(label), BulkInsertMode.OVERWRITE_EXISTING);

        assertEquals(label, load(Label.class, label.id()));
        assertThrows(DocumentIdRequiredException.class, () -> store.bulkInsert(List.of(new Label(null, "no id"))));
    }

    @Test
    void a_list_of_several_types_goes_to_each_types_table_and_numbers_are_assigned() {
        Slot first = new Slot("a");
        Slot second = new Slot("b");
        Pallet pallet = new Pallet(UUID.randomUUID(), "mixed");
        Label label = new Label(UUID.randomUUID(), "M-1");
        List<Object> documents = Arrays.asList(first, pallet, null, label, second);

        store.bulkInsert(documents, BulkInsertMode.IGNORE_DUPLICATES, 2);

        assertTrue(first.id > 0 && second.id > 0 && first.id != second.id);
        assertEquals("b", load(Slot.class, second.id).aisle);
        assertEquals("mixed", load(Pallet.class, pallet.getId()).getLabel());
        assertEquals("M-1", load(Label.class, label.id()).code());
    }

    @Test
    void the_four_modes_from_java() {
        UUID id = UUID.randomUUID();
        Pallet stored = new Pallet(id, "stored");
        store.bulkInsert(List.of(stored));

        DocumentAlreadyExistsException refused =
            assertThrows(DocumentAlreadyExistsException.class, () -> store.bulkInsert(List.of(new Pallet(id, "again")), BulkInsertMode.INSERTS_ONLY));
        assertEquals(Pallet.class, refused.getDocumentType());
        store.bulkInsert(List.of(new Pallet(id, "ignored")), BulkInsertMode.IGNORE_DUPLICATES);
        assertEquals("stored", load(Pallet.class, id).getLabel());

        // a version that is not the stored one is skipped without an error; the stored one overwrites
        Pallet stale = new Pallet(id, "stale");
        stale.setVersion(UUID.randomUUID());
        store.bulkInsert(List.of(stale), BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES);
        assertEquals("stored", load(Pallet.class, id).getLabel());
        Pallet matching = new Pallet(id, "matched");
        matching.setVersion(stored.getVersion());
        store.bulkInsert(List.of(matching), BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES);
        assertEquals("matched", load(Pallet.class, id).getLabel());
        assertNotEquals(stored.getVersion(), load(Pallet.class, id).getVersion());

        store.bulkInsert(List.of(new Pallet(id, "overwritten")), BulkInsertMode.OVERWRITE_EXISTING);
        assertEquals("overwritten", load(Pallet.class, id).getLabel());
        assertThrows(IllegalArgumentException.class, () -> store.bulkInsert(List.of(new Pallet(id, "x")), BulkInsertMode.OVERWRITE_EXISTING, 0));
    }
}
