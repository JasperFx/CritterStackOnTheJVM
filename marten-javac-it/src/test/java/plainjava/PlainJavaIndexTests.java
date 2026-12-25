package plainjava;

import net.jasperfx.marten.ComputedIndex;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.DuplicateField;
import net.jasperfx.marten.EnumStorage;
import net.jasperfx.marten.ForeignKey;
import net.jasperfx.marten.FullTextIndex;
import net.jasperfx.marten.GinIndexed;
import net.jasperfx.marten.IndexedCreatedAt;
import net.jasperfx.marten.IndexedLastModified;
import net.jasperfx.marten.IndexedTenantId;
import net.jasperfx.marten.MultiTenanted;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.TenancyScope;
import net.jasperfx.marten.TextSearchWeight;
import net.jasperfx.marten.UniqueIndex;
import net.jasperfx.marten.UniqueIndexType;
import net.jasperfx.weasel.CommandException;
import net.jasperfx.weasel.DocumentAlreadyExistsException;
import net.jasperfx.weasel.schema.CascadeAction;
import net.jasperfx.weasel.tables.IndexMethod;
import net.jasperfx.weasel.tables.SortOrder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #42, the Java path: plain Java (javac, no Kotlin compiler) declares indexes on a document type. Every form is a
 * method of the mapping builder taking member names as strings, or an annotation; an index is configured through its
 * setters and {@code named}; a bean and a record are indexed alike. A duplicated field is declared the same two ways,
 * and the two store settings for them are builder methods. A foreign key is a builder method naming the member and the
 * referenced class, or a schema, a table and a column, or an annotation; its callbacks get the key and the index. A
 * full-text, a weighted full-text and an ngram index are builder methods too, a full-text index also an annotation, and
 * the unaccent setting a builder method of the store.
 */
class PlainJavaIndexTests {
    private static final String SCHEMA = "plain_java_indexes";
    private static DocumentStore store;

    public enum Grade { STANDARD, PREMIUM }

    public static class Depot {
        public String city;
        public int docks;
        public Depot() { }
        public Depot(String city, int docks) { this.city = city; this.docks = docks; }
    }

    /** A bean, indexed from the mapping. */
    public static class Crate {
        private UUID id;
        private String label;
        private int weight;
        private Grade grade;
        private Instant packedAt;
        private Depot depot;
        private List<String> tags = new ArrayList<>();
        public Crate() { }
        public Crate(UUID id, String label, int weight) { this.id = id; this.label = label; this.weight = weight; }
        public UUID getId() { return id; }
        public void setId(UUID id) { this.id = id; }
        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
        public int getWeight() { return weight; }
        public void setWeight(int weight) { this.weight = weight; }
        public Grade getGrade() { return grade; }
        public void setGrade(Grade grade) { this.grade = grade; }
        public Instant getPackedAt() { return packedAt; }
        public void setPackedAt(Instant packedAt) { this.packedAt = packedAt; }
        public Depot getDepot() { return depot; }
        public void setDepot(Depot depot) { this.depot = depot; }
        public List<String> getTags() { return tags; }
        public void setTags(List<String> tags) { this.tags = tags; }
    }

    /** A record, indexed by annotations on its components. */
    @GinIndexed
    @IndexedLastModified
    @IndexedCreatedAt
    public record Waybill(UUID id, @UniqueIndex String number, @UniqueIndex(indexName = "route") String origin, @UniqueIndex(indexName = "route") String destination) { }

    /** A bean of a tenant, indexed by annotations on its fields. */
    @MultiTenanted
    @IndexedTenantId
    public static class Badge {
        public UUID id;
        @UniqueIndex(tenancyScope = TenancyScope.PER_TENANT, indexMethod = IndexMethod.BTREE)
        public String code;
        public Badge() { }
        public Badge(UUID id, String code) { this.id = id; this.code = code; }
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

    /** Duplicated fields by annotation: a column each, the second with a type, a constraint and an index of its own. */
    public record Parcel(
        UUID id,
        @DuplicateField String carrier,
        @DuplicateField(pgType = "text", notNull = true, indexMethod = IndexMethod.HASH, indexName = "parcels_by_code", indexSortOrder = SortOrder.ASC) String code,
        @UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD) String tracking,
        Grade grade,
        Depot depot,
        List<String> labels) {
    }

    /** Referenced by the keys below: a record and a bean. */
    public record Carrier(UUID id, String name) {
    }

    public static class Sender {
        private UUID id;

        public UUID getId() { return id; }
        public void setId(UUID id) { this.id = id; }
    }

    /** Foreign keys: one by annotation, the others declared on the mapping. */
    public record Consignment(
        UUID id,
        @ForeignKey(Carrier.class) UUID carrierId,
        UUID backupCarrierId,
        UUID senderId,
        UUID returnsToId,
        Integer zoneCode,
        Integer regionCode) {
    }

    /** Search indexes by annotation: on the record the whole document, on components the members of one configuration or name together. */
    @FullTextIndex(regConfig = "simple")
    public record Leaflet(
        UUID id,
        @FullTextIndex String heading,
        @FullTextIndex String body,
        @FullTextIndex(regConfig = "italian", indexName = "leaflets_in_italian") String testo) {
    }

    /** Search indexes from the mapping: over the whole document, over members, weighted, and by trigrams. */
    public static class Notice {
        public UUID id;
        public String title;
        public Notice() { }
        public Notice(UUID id, String title) { this.id = id; this.title = title; }
    }

    public static class Memo {
        public UUID id;
        public String title;
        public String summary;
        public String body;
        public String author;
        public Depot depot;
        public Memo() { }
        public Memo(UUID id, String title, String summary, String body, String author) {
            this.id = id; this.title = title; this.summary = summary; this.body = body; this.author = author;
        }
    }

    public static class Digest {
        public UUID id;
        public String title;
        public String author;
    }

    @BeforeAll
    static void buildTheStore() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists " + SCHEMA + " cascade"); // sql-gate: a constant
            // two tables the store does not own, for the keys that point outside the documents
            statement.execute("create schema " + SCHEMA); // sql-gate: a constant
            statement.execute("create table " + SCHEMA + ".zones (code integer primary key)"); // sql-gate: a constant
            statement.execute("create table " + SCHEMA + ".regions (code integer primary key)"); // sql-gate: a constant
            statement.execute("insert into " + SCHEMA + ".zones values (1)"); // sql-gate: a constant
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA)
            .document(Crate.class, mapping -> mapping
                .index("label")
                .index("weight", index -> {
                    index.named("crates_by_weight");
                    index.setSortOrder(SortOrder.DESC);
                    index.setPredicate("(data ->> 'weight')::integer > 10");
                })
                .index(List.of("grade", "packedAt"))
                .index(List.of("depot.city", "depot.docks"), index -> index.setCasing(ComputedIndex.Casings.LOWER))
                .index("tags", index -> index.setMethod(IndexMethod.GIN))
                .uniqueIndexNamed("one_label_per_depot", "label", "depot.city")
                .ginIndexJsonData()
                .ginIndexJsonDataMember("depot", index -> index.named("crates_depot_gin"))
                .indexLastModified(index -> index.setSortOrder(SortOrder.DESC))
                .indexCreatedAt()
                .softDeletedWithIndex(index -> index.named("crates_deleted_at"))
                .ignoreIndex("made_by_the_dba"))
            .registerDocumentType(Waybill.class)
            .registerDocumentType(Badge.class)
            .duplicatedFieldEnumStorage(EnumStorage.AS_STRING)
            .duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(true)
            .document(Parcel.class, mapping -> mapping
                .duplicate("grade")
                .duplicate("depot.city", field -> field.notNull(false).index(index -> index.named("parcels_by_city")))
                .duplicate("labels", field -> field.pgType("text[]").index(index -> index.setMethod(IndexMethod.GIN)))
                .uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, "carrier", "code")
                .uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, TenancyScope.GLOBAL, "grade", "code")
                .uniqueIndexNamed("one_parcel_per_city", UniqueIndexType.DUPLICATED_FIELD, "depot.city", "tracking")
                .uniqueIndexNamed("one_label_set", UniqueIndexType.DUPLICATED_FIELD, TenancyScope.GLOBAL, "labels"))
            .document(Consignment.class, mapping -> mapping
                .foreignKey("backupCarrierId", Carrier.class)
                .foreignKey("senderId", Sender.class, key -> {
                    key.setOnDelete(CascadeAction.CASCADE);
                    key.setOnUpdate(CascadeAction.NO_ACTION);
                    key.named("consignment_sender");
                })
                .foreignKey("returnsToId", Sender.class, key -> key.setOnDelete(CascadeAction.SET_NULL), index -> index.setMethod(IndexMethod.HASH))
                .foreignKey("zoneCode", null, "zones", "code")
                .foreignKey("regionCode", SCHEMA, "regions", "code", key -> key.named("consignment_region")))
            .useNGramSearchWithUnaccent(false)
            .registerDocumentType(Leaflet.class)
            .document(Notice.class, mapping -> mapping
                .fullTextIndex()
                .fullTextIndex("simple")
                .fullTextIndex(index -> {
                    index.setRegConfig("french");
                    index.named("notices_in_french");
                })
                .fullTextIndex("italian", index -> index.setDocumentConfig("(data ->> 'title')")))
            .document(Memo.class, mapping -> mapping
                .fullTextIndex("german", List.of("title", "depot.city"))
                .fullTextIndex(List.of("body"), index -> index.named("memos_body"))
                .fullTextIndex(List.of("summary"))
                .weightedFullTextIndex(weights -> weights.weighted("title", TextSearchWeight.A).weighted("summary", TextSearchWeight.B).weighted("body"), "spanish")
                .weightedFullTextIndex(weights -> weights.weighted("title", TextSearchWeight.A).weighted("author", TextSearchWeight.C), "english", "memos_weighted")
                .ngramIndex("title")
                .ngramIndex("author", index -> index.named("memos_author_ngram"))
                .ngramIndex(index -> index.setDataConfig("data ->> 'summary'")))
            .document(Digest.class, mapping -> mapping
                .weightedFullTextIndex(weights -> weights.weighted("title", TextSearchWeight.A).weighted("author")))
            .buildStore();
        store.getStorage().applyAllConfiguredChangesToDatabase();
    }

    private static TreeSet<String> indexesOf(String table) throws SQLException {
        TreeSet<String> names = new TreeSet<>();
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement();
             ResultSet rs = statement.executeQuery("select indexname from pg_indexes where schemaname = '" + SCHEMA + "' and tablename = '" + table + "'")) { // sql-gate: constants of this test
            while (rs.next()) names.add(rs.getString(1));
        }
        return names;
    }

    @Test
    void the_indexes_declared_in_java_are_the_tables_indexes() throws SQLException {
        assertEquals(new TreeSet<>(List.of(
                "crates_by_weight", "crates_deleted_at", "crates_depot_gin", "mt_doc_plainjavaindextests_crate_idx_data",
                "mt_doc_plainjavaindextests_crate_idx_depot_citydepot_docks", "mt_doc_plainjavaindextests_crate_idx_gradepacked_at",
                "mt_doc_plainjavaindextests_crate_idx_label", "mt_doc_plainjavaindextests_crate_idx_mt_created_at",
                "mt_doc_plainjavaindextests_crate_idx_mt_deleted", "mt_doc_plainjavaindextests_crate_idx_mt_last_modified",
                "mt_doc_plainjavaindextests_crate_idx_tags", "one_label_per_depot", "pkey_mt_doc_plainjavaindextests_crate_id")),
            indexesOf("mt_doc_plainjavaindextests_crate"));
        store.getStorage().assertDatabaseMatchesConfiguration();
    }

    @Test
    void annotations_on_a_record_and_on_fields_declare_indexes() throws SQLException {
        assertEquals(new TreeSet<>(List.of(
                "mt_doc_plainjavaindextests_waybill_idx_data", "mt_doc_plainjavaindextests_waybill_idx_mt_created_at",
                "mt_doc_plainjavaindextests_waybill_idx_mt_last_modified", "mt_doc_plainjavaindextests_waybill_uidx_number",
                "pkey_mt_doc_plainjavaindextests_waybill_id", "route")),
            indexesOf("mt_doc_plainjavaindextests_waybill"));
        assertEquals(new TreeSet<>(List.of(
                "mt_doc_plainjavaindextests_badge_idx_tenant_id", "mt_doc_plainjavaindextests_badge_uidx_code",
                "pkey_mt_doc_plainjavaindextests_badge_tenant_id_id")),
            indexesOf("mt_doc_plainjavaindextests_badge"));
    }

    @Test
    void a_unique_index_refuses_a_second_document_with_a_named_exception() {
        try (DocumentSession session = store.lightweightSession()) {
            session.store(new Waybill(UUID.randomUUID(), "W-1", "Lyon", "Turin"));
            session.saveChanges();
        }
        Waybill sameRoute = new Waybill(UUID.randomUUID(), "W-2", "Lyon", "Turin");
        try (DocumentSession session = store.lightweightSession()) {
            session.store(sameRoute);
            DocumentAlreadyExistsException refused = assertThrows(DocumentAlreadyExistsException.class, session::saveChanges);
            assertEquals(Waybill.class, refused.getDocumentType());
            assertEquals(sameRoute.id(), refused.getId());
        }

        // unique within a tenant: the same code under two tenants, never twice under one
        try (DocumentSession north = store.lightweightSession("north"); DocumentSession south = store.lightweightSession("south")) {
            north.store(new Badge(UUID.randomUUID(), "B-7"));
            north.saveChanges();
            south.store(new Badge(UUID.randomUUID(), "B-7"));
            south.saveChanges();
            south.store(new Badge(UUID.randomUUID(), "B-7"));
            assertTrue(assertThrows(DocumentAlreadyExistsException.class, south::saveChanges).getMessage().contains("Badge"));
        }
    }

    @Test
    void duplicated_fields_declared_in_java_are_columns_every_write_fills() throws SQLException {
        assertEquals(new TreeSet<>(List.of(
                "mt_doc_plainjavaindextests_parcel_idx_carrier", "mt_doc_plainjavaindextests_parcel_idx_carrier_code",
                "mt_doc_plainjavaindextests_parcel_idx_grade", "mt_doc_plainjavaindextests_parcel_idx_grade_code",
                "mt_doc_plainjavaindextests_parcel_idx_tracking", "one_label_set", "one_parcel_per_city", "parcels_by_city", "parcels_by_code",
                "pkey_mt_doc_plainjavaindextests_parcel_id")),
            indexesOf("mt_doc_plainjavaindextests_parcel"));

        Depot depot = new Depot();
        depot.city = "Lyon";
        Parcel stored = new Parcel(UUID.randomUUID(), "post", "P-1", "T-1", Grade.PREMIUM, depot, List.of("fragile", "cold"));
        Parcel copied = new Parcel(UUID.randomUUID(), "rail", "P-2", "T-2", Grade.STANDARD, null, List.of());
        try (DocumentSession session = store.lightweightSession()) {
            session.store(stored);
            session.saveChanges();
        }
        store.bulkInsert(List.of(copied));

        List<String> rows = new ArrayList<>();
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement();
             ResultSet rs = statement.executeQuery("select concat_ws('|', carrier, code, tracking, grade, depotcity, labels::text) from " + SCHEMA + ".mt_doc_plainjavaindextests_parcel order by code")) { // sql-gate: constants of this test
            while (rs.next()) rows.add(rs.getString(1));
        }
        assertEquals(List.of("post|P-1|T-1|PREMIUM|Lyon|{fragile,cold}", "rail|P-2|T-2|STANDARD|{}"), rows);
    }

    @Test
    void foreign_keys_declared_in_java_are_the_tables_constraints_and_order_the_writes() throws SQLException {
        TreeSet<String> keys = new TreeSet<>();
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement();
             ResultSet rs = statement.executeQuery("select conname || ' ' || pg_get_constraintdef(c.oid) from pg_constraint c where c.contype = 'f' and c.conrelid = 'plain_java_indexes.mt_doc_plainjavaindextests_consignment'::regclass")) {
            while (rs.next()) keys.add(rs.getString(1));
        }
        assertEquals(new TreeSet<>(List.of(
                "consignment_region FOREIGN KEY (region_code) REFERENCES plain_java_indexes.regions(code)",
                "consignment_sender FOREIGN KEY (sender_id) REFERENCES plain_java_indexes.mt_doc_plainjavaindextests_sender(id) ON DELETE CASCADE",
                "mt_doc_plainjavaindextests_consignment_backup_carrier_id_fkey FOREIGN KEY (backup_carrier_id) REFERENCES plain_java_indexes.mt_doc_plainjavaindextests_carrier(id)",
                "mt_doc_plainjavaindextests_consignment_carrier_id_fkey FOREIGN KEY (carrier_id) REFERENCES plain_java_indexes.mt_doc_plainjavaindextests_carrier(id)",
                "mt_doc_plainjavaindextests_consignment_returns_to_id_fkey FOREIGN KEY (returns_to_id) REFERENCES plain_java_indexes.mt_doc_plainjavaindextests_sender(id) ON DELETE SET NULL",
                "mt_doc_plainjavaindextests_consignment_zone_code_fkey FOREIGN KEY (zone_code) REFERENCES plain_java_indexes.zones(code)")),
            keys);
        // a key to a document type indexes its column, a key to another table does not
        assertEquals(new TreeSet<>(List.of(
                "mt_doc_plainjavaindextests_consignment_idx_backup_carrier_id", "mt_doc_plainjavaindextests_consignment_idx_carrier_id",
                "mt_doc_plainjavaindextests_consignment_idx_returns_to_id", "mt_doc_plainjavaindextests_consignment_idx_sender_id",
                "pkey_mt_doc_plainjavaindextests_consignment_id")),
            indexesOf("mt_doc_plainjavaindextests_consignment"));

        // the consignment is handed over before the documents it references, and the save orders them
        Carrier carrier = new Carrier(UUID.randomUUID(), "post");
        Sender sender = new Sender();
        sender.setId(UUID.randomUUID());
        Consignment consignment = new Consignment(UUID.randomUUID(), carrier.id(), null, sender.getId(), null, 1, null);
        try (DocumentSession session = store.lightweightSession()) {
            session.store(consignment);
            session.store(carrier);
            session.store(sender);
            session.saveChanges();
        }

        // a reference to a document, or to a row, that is not there is refused: a command exception over 23503
        for (Consignment broken : List.of(
                new Consignment(UUID.randomUUID(), UUID.randomUUID(), null, null, null, null, null),
                new Consignment(UUID.randomUUID(), null, null, null, null, 404, null))) {
            try (DocumentSession session = store.lightweightSession()) {
                session.store(broken);
                CommandException refused = assertThrows(CommandException.class, session::saveChanges);
                Throwable cause = refused;
                while (cause != null && !(cause instanceof SQLException)) cause = cause.getCause();
                assertEquals("23503", ((SQLException) cause).getSQLState());
            }
        }

        // the sender's key cascades
        try (DocumentSession session = store.lightweightSession()) {
            session.delete(Sender.class, sender.getId());
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession()) {
            assertEquals(null, session.load(Consignment.class, consignment.id()));
            assertTrue(session.load(Carrier.class, carrier.id()) != null);
        }
    }

    private static String definitionOf(String index) throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement();
             ResultSet rs = statement.executeQuery("select indexdef from pg_indexes where schemaname = '" + SCHEMA + "' and indexname = '" + index + "'")) { // sql-gate: constants of this test
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    void search_indexes_declared_in_java_are_the_tables_indexes() throws SQLException {
        assertEquals(new TreeSet<>(List.of(
                "leaflets_in_italian", "mt_doc_plainjavaindextests_leaflet_idx_fts", "mt_doc_plainjavaindextests_leaflet_simple_idx_fts",
                "pkey_mt_doc_plainjavaindextests_leaflet_id")),
            indexesOf("mt_doc_plainjavaindextests_leaflet"));
        assertEquals(new TreeSet<>(List.of(
                "mt_doc_plainjavaindextests_notice_idx_fts", "mt_doc_plainjavaindextests_notice_italian_idx_fts",
                "mt_doc_plainjavaindextests_notice_simple_idx_fts", "notices_in_french", "pkey_mt_doc_plainjavaindextests_notice_id")),
            indexesOf("mt_doc_plainjavaindextests_notice"));
        assertEquals(new TreeSet<>(List.of(
                "memos_author_ngram", "memos_body", "mt_doc_plainjavaindextests_memo_german_idx_fts", "mt_doc_plainjavaindextests_memo_idx_fts",
                "mt_doc_plainjavaindextests_memo_idx_ngram_summary", "mt_doc_plainjavaindextests_memo_idx_ngram_title",
                "mt_doc_plainjavaindextests_memo_spanish_idx_fts", "mt_memos_weighted", "pkey_mt_doc_plainjavaindextests_memo_id")),
            indexesOf("mt_doc_plainjavaindextests_memo"));
        assertEquals(new TreeSet<>(List.of("mt_doc_plainjavaindextests_digest_idx_fts", "pkey_mt_doc_plainjavaindextests_digest_id")),
            indexesOf("mt_doc_plainjavaindextests_digest"));

        // the two components of one configuration are one index, in the order the record declares them
        assertTrue(definitionOf("mt_doc_plainjavaindextests_leaflet_idx_fts").contains("(data ->> 'heading'::text) || ' '::text) || (data ->> 'body'::text)"),
            definitionOf("mt_doc_plainjavaindextests_leaflet_idx_fts"));
        assertTrue(definitionOf("mt_memos_weighted").contains("setweight("), definitionOf("mt_memos_weighted"));
        assertTrue(definitionOf("memos_author_ngram").contains("plain_java_indexes.mt_grams_vector(") && definitionOf("memos_author_ngram").contains("'author'"),
            definitionOf("memos_author_ngram"));

        // the indexes are written to and read: a memo is stored and found by its trigrams
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.store(new Memo(id, "Quarterly figures", "Up on last year", "The long text", "Ada"));
            session.store(new Notice(UUID.randomUUID(), "Closed on Friday"));
            session.store(new Leaflet(UUID.randomUUID(), "Heading", "Body", "Testo"));
            session.saveChanges();
            List<Memo> found = session.query(Memo.class,
                "where plain_java_indexes.mt_grams_vector(d.data ->> 'title', false) @@ plain_java_indexes.mt_grams_query(?, false)", "figur");
            assertEquals(List.of(id), found.stream().map(memo -> memo.id).toList());
        }
    }
}
