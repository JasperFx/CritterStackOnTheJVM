package plainjava;

import net.jasperfx.marten.DocumentIdRequiredException;
import net.jasperfx.marten.DocumentIdTypeMismatchException;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.HiloSequence;
import net.jasperfx.marten.HiloSettings;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #38, the Java path: plain Java (javac, no Kotlin compiler) keys documents by an {@code int}, a {@code long} and a
 * record wrapping one, lets the store assign a bean's id from its HiLo sequence, draws a record's id with
 * {@code nextId(Class)} before the record is constructed, and sets the HiLo settings by annotation, in the mapping
 * and for the store.
 */
class PlainJavaNumericIdTests {
    private static final String SCHEMA = "plain_java_numeric_ids";
    private static DocumentStore store;

    /** A bean with an {@code int} id: the store sets it through the setter. */
    public static class Pallet {
        private int id;
        private String contents;
        public int getId() { return id; }
        public void setId(int id) { this.id = id; }
        public String getContents() { return contents; }
        public void setContents(String contents) { this.contents = contents; }
    }

    /** Immutable, with a {@code long} id: the id is drawn with {@code nextId} first. */
    public record Consignment(long id, String destination) {}

    /** Immutable, with an {@code int} id. */
    public record Label(int id, String text) {}

    /** A strong-typed id over a {@code long}, on a public field. */
    public record ManifestNumber(long value) {}

    public static class Manifest {
        public ManifestNumber id;
        public String vessel;
    }

    /** Marten's {@code [HiloSequence(MaxLo = 5, SequenceName = "plain_java_slips")]}. */
    @HiloSequence(maxLo = 5, sequenceName = "plain_java_slips")
    public static class Slip {
        public long id;
        public String note;
    }

    /** Its settings come from the mapping. */
    public static class Chit {
        public int id;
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
            .hiloSequenceDefaults(hilo -> hilo.maxLo(10))
            .registerDocumentType(Pallet.class)
            .registerDocumentType(Consignment.class)
            .registerDocumentType(Label.class)
            .registerDocumentType(Manifest.class)
            .registerDocumentType(Slip.class)
            .document(Chit.class, mapping -> mapping.hiloSettings(hilo -> hilo.maxLo(4).sequenceName("plain_java_chits")))
            .buildStore();
    }

    @Test
    void the_settings_come_from_the_store_the_annotation_and_the_mapping() {
        assertEquals(10, store.getOptions().getHiloSequenceDefaults().getMaxLo());
        assertEquals(HiloSettings.DEFAULT_MAX_ADVANCE_TO_NEXT_HI_ATTEMPTS, store.getOptions().getHiloSequenceDefaults().getMaxAdvanceToNextHiAttempts());
        assertNull(store.mappingFor(Pallet.class).getHiloSettings(), "the store's");
        assertTrue(store.mappingFor(Pallet.class).getHasNumericId());

        HiloSettings slips = store.mappingFor(Slip.class).getHiloSettings();
        assertEquals(5, slips.getMaxLo());
        assertEquals("plain_java_slips", slips.getSequenceName());

        HiloSettings chits = store.mappingFor(Chit.class).getHiloSettings();
        assertEquals(4, chits.getMaxLo());
        assertEquals("plain_java_chits", chits.getSequenceName());

        assertEquals(7, HiloSettings.builder().maxLo(7).build().getMaxLo());
    }

    @Test
    void a_beans_int_id_and_a_wrapped_long_id_are_assigned_at_the_call() {
        Pallet first = new Pallet();
        first.setContents("bricks");
        Pallet second = new Pallet();
        second.setContents("tiles");
        Manifest manifest = new Manifest();
        manifest.vessel = "Heron";

        try (DocumentSession session = store.lightweightSession()) {
            session.store(first, second, manifest);
            assertTrue(first.getId() > 0, "assigned by store(), before saveChanges()");
            assertEquals(first.getId() + 1, second.getId());
            assertNotNull(manifest.id);
            assertTrue(manifest.id.value() > 0);
            session.saveChanges();
        }

        try (QuerySession query = store.querySession()) {
            assertEquals("tiles", query.load(Pallet.class, second.getId()).getContents());
            assertEquals("Heron", query.load(Manifest.class, manifest.id).vessel);
            assertEquals(2, query.loadMany(Pallet.class, List.of(first.getId(), second.getId())).size());
            assertTrue(query.checkExists(Manifest.class, manifest.id));
            assertThrows(DocumentIdTypeMismatchException.class, () -> query.load(Pallet.class, 1L));
            assertThrows(DocumentIdTypeMismatchException.class, () -> query.load(Manifest.class, 1L));
        }
    }

    @Test
    void a_records_id_is_drawn_with_next_id_before_the_record_is_constructed() {
        try (DocumentSession session = store.lightweightSession()) {
            DocumentIdRequiredException refused =
                assertThrows(DocumentIdRequiredException.class, () -> session.store(new Consignment(0, "nowhere")));
            assertTrue(refused.getMessage().contains("session.nextId(Consignment.class)"), refused.getMessage());
            assertThrows(DocumentIdRequiredException.class, () -> session.insert(new Label(0, "blank")));

            long id = session.nextId(Consignment.class);
            int labelId = session.nextIntId(Label.class);
            session.store(new Consignment(id, "Leeds"), new Label(labelId, "fragile"));
            session.saveChanges();

            assertEquals(id + 1, session.nextId(Consignment.class));
            assertThrows(IllegalArgumentException.class, () -> session.nextIntId(Consignment.class));

            try (QuerySession query = store.querySession()) {
                assertEquals(new Consignment(id, "Leeds"), query.load(Consignment.class, id));
                assertEquals("Leeds", query.load(Consignment.class, (int) id).destination(), "an Integer is taken for a long id");
                assertEquals(new Label(labelId, "fragile"), query.load(Label.class, labelId));
            }
        }
    }

    @Test
    void the_floor_of_a_sequence_is_reset_through_the_stores_advanced_operations() {
        store.getAdvanced().resetHiloSequenceFloor(Slip.class, 500);

        Slip slip = new Slip();
        slip.note = "above the floor";
        try (DocumentSession session = store.lightweightSession()) {
            session.store(slip);
            session.saveChanges();
        }

        assertTrue(slip.id > 500, "id " + slip.id);
        try (QuerySession query = store.querySession()) {
            assertEquals("above the floor", query.load(Slip.class, slip.id).note);
        }
    }
}
