package plainjava;

import net.jasperfx.marten.AdvancedSql;
import net.jasperfx.marten.BatchResult;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QueryBatch;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.Row2;
import net.jasperfx.marten.Row3;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.weasel.DbObjectName;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * #41, the Java path: plain Java (javac, no Kotlin compiler) reads through raw SQL. Every form is an overload Java can
 * call: the values as trailing arguments, another placeholder character first, or a {@code Map} of names; a row of
 * two or three values is a {@code Row2} or {@code Row3} with getters; a stream is a {@code java.util.stream.Stream}
 * in a try-with-resources.
 */
class PlainJavaRawSqlTests {
    private static final String SCHEMA = "plain_java_raw_sql";
    private static DocumentStore store;

    public static class Crate {
        public UUID id;
        public String label;
        public int weight;
        public Crate() { }
        public Crate(String label, int weight) { this.label = label; this.weight = weight; }
    }

    /** No id: read from JSON. */
    public static class Summary {
        public String label;
        public int total;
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
            statement.execute("drop schema if exists plain_java_raw_sql cascade");
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA)
            .registerDocumentType(Crate.class)
            .buildStore();
        store.getStorage().applyAllConfiguredChangesToDatabase();
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("create sequence plain_java_raw_sql.crate_numbers start 100");
        }
        try (DocumentSession session = store.lightweightSession()) {
            session.store(new Crate("a", 5), new Crate("b", 15), new Crate("c", 25));
            session.saveChanges();
        }
    }

    private static List<String> labels(List<Crate> crates) {
        return crates.stream().map(c -> c.label).collect(Collectors.toList());
    }

    @Test
    void a_query_by_sql_takes_values_another_placeholder_or_a_map_of_names() {
        try (QuerySession session = store.querySession()) {
            List<Crate> heavy = session.query(Crate.class, "where (d.data ->> 'weight')::int > ? order by d.data ->> 'label'", 10);
            assertEquals(Arrays.asList("b", "c"), labels(heavy));

            List<Crate> custom = session.query(Crate.class, '^', "where d.data ? 'label' and d.data ->> 'label' = ^", "a");
            assertEquals(Arrays.asList("a"), labels(custom));

            List<Crate> named = session.query(Crate.class, "where d.data ->> 'label' = :label or (d.data ->> 'weight')::int = :weight order by d.data ->> 'label'",
                Map.of("label", "a", "weight", 25));
            assertEquals(Arrays.asList("a", "c"), labels(named));

            List<Crate> all = session.query(Crate.class, "order by d.data ->> 'label' desc");
            assertEquals(Arrays.asList("c", "b", "a"), labels(all));

            List<Long> count = session.query(Long.class, "select count(*) from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where (data ->> 'weight')::int < ?", 20);
            assertEquals(Arrays.asList(2L), count);

            List<Integer> nothing = session.query(Integer.class, "select max((data ->> 'weight')::int) from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where false");
            assertNull(nothing.get(0), "a SQL null is a null element");

            assertThrows(IllegalArgumentException.class, () -> session.query(Crate.class, "where d.id = ?"));
        }
    }

    @Test
    void advanced_sql_reads_one_two_or_three_values_a_row() {
        try (QuerySession session = store.querySession()) {
            AdvancedSql sql = session.getAdvancedSql();

            List<String> one = sql.query(String.class, "select data ->> 'label' from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate order by 1");
            assertEquals(Arrays.asList("a", "b", "c"), one);
            assertEquals(Arrays.asList("b"), sql.query(String.class, '^',
                "select data ->> 'label' from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where (data ->> 'weight')::int = ^", 15));
            assertEquals(Arrays.asList("c"), sql.query(String.class,
                "select data ->> 'label' from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where (data ->> 'weight')::int = :weight", Map.of("weight", 25)));

            List<Row2<Crate, Long>> two = sql.query(Crate.class, Long.class,
                "select row(id, data), row(count(*) over()) from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where (data ->> 'weight')::int > ? order by data ->> 'label'", 10);
            assertEquals(2, two.size());
            assertEquals("b", two.get(0).getFirst().label);
            assertEquals(2L, two.get(0).getSecond());
            assertEquals(1, sql.query(Crate.class, Long.class, '^',
                "select row(id, data), row(1::bigint) from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where data ->> 'label' = ^", "a").size());
            assertEquals(1, sql.query(Crate.class, Long.class,
                "select row(id, data), row(1::bigint) from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where data ->> 'label' = :label", Map.of("label", "a")).size());

            List<Row3<UUID, Summary, Integer>> three = sql.query(UUID.class, Summary.class, Integer.class,
                "select row(id), row(json_build_object('label', data ->> 'label', 'total', 3)), row((data ->> 'weight')::int) "
                    + "from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate order by data ->> 'label'");
            assertEquals("a", three.get(0).getSecond().label);
            assertEquals(3, three.get(0).getSecond().total);
            assertEquals(5, three.get(0).getThird());
            assertEquals(new Row3<>(1, "x", true), sql.query(Integer.class, String.class, Boolean.class, '^', "select row(^::int), row('x'), row(true)", 1).get(0));
            assertEquals(new Row3<>(1, "x", true),
                sql.query(Integer.class, String.class, Boolean.class, "select row(:n::int), row('x'), row(true)", Map.of("n", 1)).get(0));
        }
    }

    @Test
    void a_stream_is_closed_like_any_other() {
        try (DocumentSession session = store.identitySession()) {
            AdvancedSql sql = session.getAdvancedSql();
            Crate first;
            try (Stream<Crate> crates = sql.stream(Crate.class,
                "select id, data from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where (data ->> 'weight')::int > ? order by data ->> 'label'", 0)) {
                first = crates.findFirst().orElseThrow();
            }
            assertEquals("a", first.label);
            assertSame(first, session.load(Crate.class, first.id), "the identity map holds what the stream read");

            try (Stream<String> labels = sql.stream(String.class, '^',
                "select data ->> 'label' from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where (data ->> 'weight')::int > ^ order by 1", 10)) {
                assertEquals(Arrays.asList("b", "c"), labels.collect(Collectors.toList()));
            }
            try (Stream<String> labels = sql.stream(String.class,
                "select data ->> 'label' from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate where data ->> 'label' = :label", Map.of("label", "c"))) {
                assertEquals(Arrays.asList("c"), labels.collect(Collectors.toList()));
            }
            try (Stream<Row2<Crate, Long>> rows = sql.stream(Crate.class, Long.class,
                "select row(id, data), row(count(*) over()) from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate order by data ->> 'label'")) {
                assertEquals(Arrays.asList(3L, 3L, 3L), rows.map(Row2::getSecond).collect(Collectors.toList()));
            }
            try (Stream<Row3<UUID, String, Integer>> rows = sql.stream(UUID.class, String.class, Integer.class,
                "select row(id), row(data ->> 'label'), row((data ->> 'weight')::int) from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate order by data ->> 'label'")) {
                assertEquals(Arrays.asList(5, 15, 25), rows.map(Row3::getThird).collect(Collectors.toList()));
            }
        }
    }

    @Test
    void queries_by_sql_ride_in_a_batch() {
        try (QuerySession session = store.querySession()) {
            QueryBatch batch = session.createBatchQuery();
            BatchResult<List<Crate>> heavy = batch.query(Crate.class, "where (d.data ->> 'weight')::int > ? order by d.data ->> 'label'", 10);
            BatchResult<List<Crate>> custom = batch.query(Crate.class, '^', "where d.data ->> 'label' = ^", "a");
            BatchResult<List<Crate>> named = batch.query(Crate.class, "where d.data ->> 'label' = :label", Map.of("label", "c"));
            BatchResult<List<Long>> count = batch.query(Long.class, "select count(*) from plain_java_raw_sql.mt_doc_plainjavarawsqltests_crate");
            long before = session.getRequestCount();
            batch.execute();
            assertEquals(before + 1, session.getRequestCount());
            assertEquals(Arrays.asList("b", "c"), labels(heavy.get()));
            assertEquals(Arrays.asList("a"), labels(custom.get()));
            assertEquals(Arrays.asList("c"), labels(named.get()));
            assertEquals(Arrays.asList(3L), count.get());
        }
    }

    @Test
    void the_next_value_of_a_sequence_by_its_name_or_its_object_name() {
        try (QuerySession session = store.querySession()) {
            int first = session.nextSequenceValue("plain_java_raw_sql.crate_numbers");
            int second = session.nextSequenceValue(new DbObjectName(SCHEMA, "crate_numbers"));
            long third = session.nextSequenceValueAsLong("plain_java_raw_sql.crate_numbers");
            long fourth = session.nextSequenceValueAsLong(new DbObjectName(SCHEMA, "crate_numbers"));
            assertEquals(Arrays.asList(first + 1L, first + 2L, first + 3L), Arrays.asList((long) second, third, fourth));
        }
    }
}
