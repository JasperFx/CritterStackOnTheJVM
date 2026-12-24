package plainjava;

import net.jasperfx.documents.PatchExpression;
import net.jasperfx.documents.RemoveAction;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #39, the Java path: plain Java (javac, no Kotlin compiler) patches a stored document by id through
 * {@code DocumentSession.patch(Class, id)}. A member is named by a path of the members' names, the varargs of
 * {@code duplicate} and the {@code Number} of {@code increment} are what Java passes, and a bean and a record are
 * patched alike.
 */
class PlainJavaPatchingTests {
    private static final String SCHEMA = "plain_java_patching";
    private static DocumentStore store;

    public static class Dock {
        public String name;
        public Integer berth;
    }

    /** A bean: getters and setters, a list, a map and a nested bean. */
    public static class Crate {
        private UUID id;
        private String label;
        private String copy;
        private int count;
        private long weightInGrams;
        private double volume;
        private BigDecimal price = BigDecimal.ZERO;
        private List<String> marks = new ArrayList<>();
        private Map<String, Integer> perBay = new HashMap<>();
        private Dock dock;
        public UUID getId() { return id; }
        public void setId(UUID id) { this.id = id; }
        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
        public String getCopy() { return copy; }
        public void setCopy(String copy) { this.copy = copy; }
        public int getCount() { return count; }
        public void setCount(int count) { this.count = count; }
        public long getWeightInGrams() { return weightInGrams; }
        public void setWeightInGrams(long weightInGrams) { this.weightInGrams = weightInGrams; }
        public double getVolume() { return volume; }
        public void setVolume(double volume) { this.volume = volume; }
        public BigDecimal getPrice() { return price; }
        public void setPrice(BigDecimal price) { this.price = price; }
        public List<String> getMarks() { return marks; }
        public void setMarks(List<String> marks) { this.marks = marks; }
        public Map<String, Integer> getPerBay() { return perBay; }
        public void setPerBay(Map<String, Integer> perBay) { this.perBay = perBay; }
        public Dock getDock() { return dock; }
        public void setDock(Dock dock) { this.dock = dock; }
    }

    /** Immutable: a patch changes the stored JSON, and the next load constructs the record from it. */
    public record Seal(UUID id, String code, int uses, List<Integer> checks) {}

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
            .registerDocumentType(Crate.class)
            .registerDocumentType(Seal.class)
            .buildStore();
    }

    private static Crate aCrate() {
        Crate crate = new Crate();
        crate.setId(UUID.randomUUID());
        crate.setLabel("fragile");
        crate.setCount(1);
        crate.setWeightInGrams(1_000L);
        crate.setVolume(1.5);
        crate.setPrice(new BigDecimal("11.2"));
        crate.getMarks().add("a");
        crate.getPerBay().put("north", 1);
        Dock dock = new Dock();
        dock.name = "east";
        crate.setDock(dock);
        try (DocumentSession session = store.lightweightSession()) {
            session.store(crate);
            session.saveChanges();
        }
        return crate;
    }

    private static Crate load(UUID id) {
        try (QuerySession query = store.querySession()) {
            return query.load(Crate.class, id);
        }
    }

    @Test
    void a_bean_is_patched_by_id_with_paths_of_its_member_names() {
        Crate crate = aCrate();

        try (DocumentSession session = store.lightweightSession()) {
            PatchExpression<Crate> patch = session.patch(Crate.class, crate.getId());
            patch.set("label", "sturdy")
                .duplicate("label", "copy", "dock.name")
                .set("dock.name", "west")
                .increment("count")
                .increment("count", 2)
                .increment("weightInGrams", 500L)
                .increment("volume", 0.25)
                .increment("price", new BigDecimal("2.4"))
                .increment("perBay.north", 4)
                .set("perBay.south", 7);
            session.saveChanges();
        }

        Crate loaded = load(crate.getId());
        assertEquals("sturdy", loaded.getLabel());
        assertEquals("west", loaded.getDock().name);
        assertEquals("sturdy", loaded.getCopy());
        assertEquals(4, loaded.getCount());
        assertEquals(1_500L, loaded.getWeightInGrams());
        assertEquals(1.75, loaded.getVolume(), 0.000001);
        assertEquals(0, new BigDecimal("13.6").compareTo(loaded.getPrice()));
        assertEquals(Map.of("north", 5, "south", 7), loaded.getPerBay());
    }

    @Test
    void the_list_and_map_actions_and_the_by_name_forms() {
        Crate crate = aCrate();

        try (DocumentSession session = store.lightweightSession()) {
            session.patch(Crate.class, crate.getId())
                .append("marks", "b")
                .appendIfNotExists("marks", "b")
                .insert("marks", "first", 0)
                .insertIfNotExists("marks", "last")
                .append("marks", "a")
                .remove("marks", "a", RemoveAction.REMOVE_ALL)
                .append("perBay", "south", 2)
                .appendIfNotExists("perBay", "south", 9)
                .remove("perBay", "north")
                .setByName("legacyLabel", "old")
                .setByName("legacyBerth", "dock", 12)
                .delete("copy");
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession()) {
            session.patch(Crate.class, crate.getId())
                .rename("legacyLabel", "label")
                .rename("legacyBerth", "dock.berth")
                .deleteByName("volume")
                .deleteByName("name", "dock");
            session.saveChanges();
        }

        Crate loaded = load(crate.getId());
        assertEquals(List.of("first", "b", "last"), loaded.getMarks());
        assertEquals(Map.of("south", 2), loaded.getPerBay());
        assertEquals("old", loaded.getLabel());
        assertEquals(12, loaded.getDock().berth);
        assertNull(loaded.getDock().name);
        assertNull(loaded.getCopy());
        assertEquals(0.0, loaded.getVolume());
    }

    @Test
    void a_record_is_patched_like_a_bean() {
        Seal seal = new Seal(UUID.randomUUID(), "S-1", 1, List.of(1, 2, 2));
        try (DocumentSession session = store.lightweightSession()) {
            session.store(seal);
            session.patch(Seal.class, seal.id()).increment("uses", 4).remove("checks", 2).set("code", "S-2");
            session.saveChanges();
        }

        try (QuerySession query = store.querySession()) {
            assertEquals(new Seal(seal.id(), "S-2", 5, List.of(1, 2)), query.load(Seal.class, seal.id()));
        }
    }

    @Test
    void a_path_that_names_no_member_is_refused_when_the_action_is_added() {
        try (DocumentSession session = store.lightweightSession()) {
            PatchExpression<Crate> patch = session.patch(Crate.class, UUID.randomUUID());

            IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class, () -> patch.set("lable", "x"));
            assertTrue(unknown.getMessage().contains("no member 'lable'"), unknown.getMessage());
            assertThrows(IllegalArgumentException.class, () -> patch.increment("label"));
            assertThrows(IllegalArgumentException.class, () -> patch.increment("count", 1.5));
            assertThrows(IllegalArgumentException.class, () -> patch.append("label", "x"));
            assertThrows(IllegalArgumentException.class, () -> patch.duplicate("label"));

            // nothing was added: the patch is empty, and an empty patch is not sent
            session.saveChanges();
        }
    }
}
