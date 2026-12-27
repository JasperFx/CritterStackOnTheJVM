package plainjava;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.query.DocumentQuery;
import net.jasperfx.marten.query.ProjectedQuery;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * The query DSL spike (#28): the translation table's Java column is code, compiled by javac alone. Each shape of
 * {@link PlainJavaLinqShapes} is what its state says: a built one writes a statement, one outside the slice is
 * refused by the slice's compiler, and a proposed one is refused at the call. The statements go to
 * {@code build/spike-results/query-dsl-shapes-java.md}, which {@code docs/spikes/query-dsl/translation/generate.py}
 * sets beside the ones the Kotlin forms write: the same shape gives the same statement from both languages.
 */
class PlainJavaLinqShapesTests {
    private static final String SCHEMA = "plain_java_query_shapes";
    private static DocumentStore store;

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
            statement.execute("drop schema if exists plain_java_query_shapes cascade");
        }
        store = StoreOptions.builder(dataSource()).databaseSchemaName(SCHEMA).buildStore();
    }

    @AfterAll
    static void closeTheStore() {
        store.close();
    }

    private static String statement(Object written) {
        if (written instanceof DocumentQuery<?> query) return query.toCommand().getSql();
        if (written instanceof ProjectedQuery<?> query) return query.toCommand().getSql();
        throw new AssertionError("a built shape answers a query, and this is " + (written == null ? "null" : written.getClass().getName()));
    }

    /** The statement with the table's and the schema's names taken out: the Kotlin twins of these documents are other classes. */
    private static String portable(String sql) {
        return sql.replaceAll(" from " + SCHEMA + "\\.mt_doc_[a-z0-9_]+ as d", " from <table> as d").replace(SCHEMA + ".", "<schema>.");
    }

    @Test
    void everyShapeOfTheTranslationTableIsWhatItsStateSays() throws IOException {
        List<String> wrong = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        try (QuerySession session = store.querySession()) {
            PlainJavaLinqShapes.Sources sources = new PlainJavaLinqShapes.Sources(session);
            for (PlainJavaLinqShapes.Shape shape : PlainJavaLinqShapes.ALL) {
                String outcome;
                try {
                    outcome = "BUILT\t" + portable(statement(shape.write().apply(sources)));
                } catch (UnsupportedOperationException e) {
                    String message = e.getMessage();
                    String detail = message.substring(message.indexOf("): ") + 3);
                    if (message.startsWith("Proposed by the query DSL spike and not built")) outcome = "PROPOSED\t" + detail;
                    else if (message.startsWith("Outside the query spike's slice")) outcome = "OUTSIDE_SLICE\t" + detail;
                    else throw e;
                }
                lines.add(shape.id() + "\t" + outcome);
                if (!outcome.startsWith(shape.state().name() + "\t")) wrong.add(shape.id() + " is declared " + shape.state() + " and is " + outcome);
            }
        }
        Path results = Path.of("build/spike-results");
        Files.createDirectories(results);
        Files.write(results.resolve("query-dsl-shapes-java.md"), lines);
        assertEquals(List.of(), wrong);
    }

    @Test
    void noShapeIsListedTwice() {
        List<String> ids = PlainJavaLinqShapes.ALL.stream().map(PlainJavaLinqShapes.Shape::id).toList();
        assertEquals(ids.stream().distinct().toList(), ids);
        assertTrue(ids.size() > 90, ids.size() + " shapes");
    }
}
