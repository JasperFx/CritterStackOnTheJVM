package plainjava;

import net.jasperfx.documents.DocumentCommitListener;
import net.jasperfx.marten.ChangeSet;
import net.jasperfx.marten.ConcurrencyChecks;
import net.jasperfx.marten.CorrelationSource;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentSessionListener;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.DocumentTracking;
import net.jasperfx.marten.IsolationLevel;
import net.jasperfx.marten.QueryBatch;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.SessionOptions;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.weasel.CommandBuilder;
import net.jasperfx.weasel.DbObjectName;
import net.jasperfx.weasel.StorageOperation;
import net.jasperfx.weasel.tables.Table;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #33, the Java path: plain Java (javac, no Kotlin compiler) opens every form of session, queues work, saves it as
 * one unit of work, and registers listeners and a correlation source, with nothing Kotlin-only in the way.
 */
class PlainJavaSessionTests {
    private static final String SCHEMA = "plain_java_sessions";
    private static final List<String> CALLS = new ArrayList<>();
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
            statement.execute("drop schema if exists " + SCHEMA + " cascade"); // sql-gate: a constant
        }
        Table audit = new Table(new DbObjectName(SCHEMA, "audit"));
        audit.addColumn("id", "uuid").asPrimaryKey();
        audit.addColumn("note", "varchar");

        store = StoreOptions.builder(dataSource())
            .databaseSchemaName(SCHEMA)
            .addSchemaObject(audit)
            // a store-wide listener, overriding only what it needs
            .listener(new DocumentSessionListener() {
                @Override
                public void afterCommit(DocumentSession session, ChangeSet commit) {
                    CALLS.add("store:after:" + commit.operations().size());
                }
            })
            // JasperFx's store-agnostic commit listener, as a lambda
            .commitListener((DocumentCommitListener) (session, commit) -> CALLS.add("agnostic:after"))
            .correlationSource(new CorrelationSource() {
                @Override
                public String correlationId() {
                    return "java-trace";
                }
            })
            .events(events -> events.useIdentityMapForAggregates(true))
            .buildStore();
        store.getStorage().applyAllConfiguredChangesToDatabase();
    }

    private static long auditRows(String note) throws SQLException {
        try (Connection conn = dataSource().getConnection();
             PreparedStatement ps = conn.prepareStatement("select count(*) from " + SCHEMA + ".audit where note = ?")) { // sql-gate: a constant
            ps.setString(1, note);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    @Test
    void every_form_of_session_opens_from_java() {
        SessionOptions options = SessionOptions.builder()
            .tracking(DocumentTracking.IDENTITY_ONLY)
            .tenantId("acme")
            .timeout(Duration.ofSeconds(2))
            .isolationLevel(IsolationLevel.READ_COMMITTED)
            .concurrencyChecks(ConcurrencyChecks.ENABLED)
            .allowAnyTenant(false)
            .build();

        try (DocumentSession session = store.lightweightSession()) {
            assertEquals("*DEFAULT*", session.getTenantId());
            assertEquals("java-trace", session.getCorrelationId());
            assertNull(session.getCausationId());
            assertEquals(0, session.getRequestCount());
        }
        try (DocumentSession session = store.lightweightSession("acme")) { assertEquals("acme", session.getTenantId()); }
        try (DocumentSession session = store.lightweightSession(options)) { assertEquals("acme", session.getTenantId()); }
        try (DocumentSession session = store.identitySession()) { assertEquals(store, session.getStore()); }
        try (DocumentSession session = store.identitySession("acme")) { assertEquals("acme", session.getTenantId()); }
        try (DocumentSession session = store.identitySession(options)) { assertEquals(store.getSerializer(), session.getSerializer()); }
        try (QuerySession session = store.querySession()) { assertEquals("*DEFAULT*", session.getTenantId()); }
        try (QuerySession session = store.querySession("acme")) { assertEquals("acme", session.forTenant("other").forTenant("acme").getTenantId()); }
        try (QuerySession session = store.querySession(options)) { assertEquals("acme", session.getTenantId()); }
        try (DocumentSession session = store.openSession(options)) { assertEquals(ConcurrencyChecks.ENABLED, session.getConcurrencyChecks()); }
        try (DocumentSession session = store.openSession(SessionOptions.forTenant("acme"))) { assertEquals("acme", session.getTenantId()); }
        assertThrows(IllegalArgumentException.class, () -> SessionOptions.builder().timeout(Duration.ofSeconds(-1)));
    }

    /** An operation written in Java, as an outbox would queue one. */
    private static final class InsertAudit implements StorageOperation {
        private final UUID id;
        private final String note;

        InsertAudit(UUID id, String note) { this.id = id; this.note = note; }

        @Override
        public void configureCommand(CommandBuilder builder) {
            builder.append("insert into " + SCHEMA + ".audit (id, note) values (").appendParameter(id).append(", ").appendParameter(note).append(")"); // sql-gate: a constant
        }
    }

    @Test
    void a_session_queues_work_and_saves_it_as_one_unit_of_work() throws SQLException {
        String note = "java-" + UUID.randomUUID();
        List<String> own = new ArrayList<>();
        SessionOptions options = SessionOptions.builder()
            .listener(new DocumentSessionListener() {
                @Override
                public void beforeSaveChanges(DocumentSession session) { own.add("before"); }
            })
            .build();
        try (DocumentSession session = store.lightweightSession(options)) {
            session.setCorrelationId("set-by-the-caller");
            session.setCausationId("cause");
            session.setLastModifiedBy("pat");
            session.setHeader("region", "eu");
            assertEquals("eu", session.getHeader("region"));
            assertEquals("set-by-the-caller", session.getCorrelationId());

            session.queueOperation(new InsertAudit(UUID.randomUUID(), note));
            session.queueSqlCommand("insert into plain_java_sessions.audit (id, note) values (?, ?)", UUID.randomUUID(), note);
            session.queueSqlCommand('^', "insert into plain_java_sessions.audit (id, note) values (^, ^)", UUID.randomUUID(), note);
            assertThrows(IllegalArgumentException.class, () -> session.queueSqlCommand("select 1; select 2"));
            assertTrue(session.getPendingChanges().hasOutstandingWork());
            assertEquals(3, session.getPendingChanges().operations().size());

            CALLS.clear();
            session.saveChanges();
            assertEquals(List.of("before"), own);
            assertEquals(List.of("store:after:3", "agnostic:after"), CALLS);
            assertFalse(session.getPendingChanges().hasOutstandingWork());
            assertEquals(1, session.getRequestCount());

            // discarded work is never written
            session.queueSqlCommand("insert into plain_java_sessions.audit (id, note) values (?, ?)", UUID.randomUUID(), note);
            session.ejectAllPendingChanges();
            session.saveChanges();

            // an empty batch makes no round trip; a result is read only after execute()
            QueryBatch batch = session.createBatchQuery();
            batch.execute();
            assertEquals(1, session.getRequestCount());
            session.useIdentityMapFor(String.class);
            session.ejectAllOfType(String.class);
        }
        assertEquals(3, auditRows(note));
    }

    @Test
    void a_serializable_session_and_a_tenant_session_work_from_java() throws SQLException {
        String note = "serializable-" + UUID.randomUUID();
        SessionOptions options = SessionOptions.builder().isolationLevel(IsolationLevel.SERIALIZABLE).timeout(Duration.ofSeconds(5)).build();
        try (DocumentSession session = store.lightweightSession(options)) {
            DocumentSession other = session.forTenant("other");
            other.queueSqlCommand("insert into plain_java_sessions.audit (id, note) values (?, ?)", UUID.randomUUID(), note);
            session.saveChanges();
        }
        assertEquals(1, auditRows(note));
    }
}
