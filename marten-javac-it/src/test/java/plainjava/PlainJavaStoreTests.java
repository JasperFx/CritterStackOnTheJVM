package plainjava;

import net.jasperfx.events.StreamIdentity;
import net.jasperfx.events.TenancyStyle;
import net.jasperfx.events.TenantIdStyle;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.EventStoreStatistics;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.WriteRetryRuleSet;
import net.jasperfx.weasel.StoreObserver;
import net.jasperfx.weasel.schema.AutoCreate;
import net.jasperfx.weasel.schema.SchemaPatchDifference;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #32, the Java path: plain Java (javac, no Kotlin compiler, no HikariCP) configures a store through its builder,
 * every setting a builder member, and runs its schema and store-level calls against PostgreSQL.
 */
class PlainJavaStoreTests {
    private static final String SCHEMA = "plain_java_store";

    /** The spike's database, with the session timeout the store's startup check asks for. */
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

    @Test
    void a_store_is_configured_through_the_builder_and_every_setting_is_a_builder_member() {
        StoreOptions options = StoreOptions.builder(dataSource())
            .storeName("orders")
            .databaseSchemaName(SCHEMA)
            .autoCreate(AutoCreate.CREATE_ONLY)
            .commandTimeout(Duration.ofSeconds(8))
            .nameDataLength(64)
            .applyChangesLockTimeout(Duration.ofSeconds(5))
            .tenantIdStyle(TenantIdStyle.FORCE_LOWER_CASE)
            .defaultTenantUsageEnabled(false)
            .observer(new StoreObserver() { })
            .events(events -> events
                .databaseSchemaName(SCHEMA + "_events")
                .streamIdentity(StreamIdentity.AS_STRING)
                .tenancyStyle(TenancyStyle.CONJOINED)
                .enableAllMetadata()
                .enableUniqueIndexOnEventId(true))
            .resilience(resilience -> resilience
                .readMaxAttempts(3)
                .writeMaxAttempts(5)
                .writeRetryBaseDelay(Duration.ofMillis(25))
                .writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY)
                .conflictRerunEnabled(true)
                .conflictRerunMaxAttempts(8))
            .build();

        assertEquals("orders", options.getStoreName());
        assertEquals(AutoCreate.CREATE_ONLY, options.getAutoCreate());
        assertEquals(Duration.ofSeconds(8), options.getCommandTimeout());
        assertEquals("acme", options.resolveTenantId("ACME"));
        assertEquals(StreamIdentity.AS_STRING, options.getEvents().getStreamIdentity());
        assertEquals(SCHEMA + "_events", options.getEvents().getDatabaseSchemaName());
        assertTrue(options.getEvents().getMetadata().getHeadersEnabled());
        assertEquals(5, options.getResilience().writeRetryPolicy().maxAttempts);
        assertNotEquals(4004, options.getApplyChangesLockId());

        // a second store that differs in one setting
        StoreOptions billing = options.toBuilder().storeName("billing").build();
        assertNotEquals(options.getApplyChangesLockId(), billing.getApplyChangesLockId());
    }

    @Test
    void a_store_applies_asserts_and_exports_its_schema_and_answers_store_level_calls() throws SQLException {
        PGSimpleDataSource ds = dataSource();
        try (Connection conn = ds.getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_store cascade");
        }

        try (DocumentStore store = StoreOptions.builder(ds).databaseSchemaName(SCHEMA).buildStore()) {
            assertTrue(store.getStorage().toDatabaseScript().contains("plain_java_store.mt_events"));
            assertEquals(SchemaPatchDifference.CREATE, store.getStorage().applyAllConfiguredChangesToDatabase());
            store.getStorage().assertDatabaseMatchesConfiguration();
            assertEquals(SchemaPatchDifference.NONE, store.getStorage().createMigration().getDifference());

            EventStoreStatistics statistics = store.getAdvanced().fetchEventStoreStatistics();
            assertEquals(0, statistics.getEventCount());
            assertEquals(0, statistics.getStreamCount());

            store.getAdvanced().getClean().deleteSingleEventStream(UUID.randomUUID());
            store.getAdvanced().getClean().deleteAllEventData();
            store.getAdvanced().getClean().completelyRemoveAll();
        }

        // The data source is the application's: the store left it open
        try (Connection conn = ds.getConnection()) {
            assertTrue(conn.isValid(2));
        }
    }

    @Test
    void the_default_store_needs_only_a_data_source() {
        DocumentStore store = DocumentStore.forDataSource(dataSource());
        assertEquals("Marten", store.getStoreName());
        assertEquals("public", store.getOptions().getDatabaseSchemaName());
        assertEquals(AutoCreate.CREATE_OR_UPDATE, store.getOptions().getAutoCreate());
        assertEquals(4004, store.getOptions().getApplyChangesLockId());
    }
}
