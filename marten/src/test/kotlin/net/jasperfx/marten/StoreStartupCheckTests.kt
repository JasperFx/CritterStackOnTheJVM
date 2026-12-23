package net.jasperfx.marten

import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * The store's two startup checks (#32), each with the message it fails with.
 *
 * 1. The session timeout: the default retry rules need `idle_in_transaction_session_timeout` on the server or
 *    `tcp_user_timeout` on the connection.
 * 2. The shared database: `mt_quick_append_events` in another form than the store's own means another store with
 *    different event settings shares the schema. The forms here are written by hand, as Marten 10 creates them for
 *    each setting; the interop harness repeats the check against what released .NET Marten really creates
 *    (`SharedDatabaseCheckTests`).
 */
class StoreStartupCheckTests {
    private val withTimeout = TestDataSource()
    private val withoutTimeouts = TestDataSource(extra = TestDataSource.WITHOUT_TIMEOUTS)

    @BeforeEach
    fun emptySchema() = TestSchemas.drop(withTimeout, SCHEMA)

    // ---------------------------------------------------------------- check 1: the session timeout

    @Test
    fun without_either_timeout_the_default_retry_rules_are_refused_and_the_message_names_both_settings() {
        val store = StoreOptions.builder(withoutTimeouts).databaseSchemaName(SCHEMA).storeName("orders").buildStore()

        val refused = assertThrows(SessionTimeoutNotConfiguredException::class.java) { store.storage.applyAllConfiguredChangesToDatabase() }

        val message = refused.message!!
        assertTrue(message.contains("idle_in_transaction_session_timeout"), message)
        assertTrue(message.contains("tcp_user_timeout"), message)
        assertTrue(message.contains("Store 'orders'"), message)
        assertTrue(message.contains("WriteRetryRuleSet.MARTEN_PARITY"), "the message gives the way out that needs no server setting: $message")
        assertFalse(StoreTesting.relationExists(withTimeout, SCHEMA, "mt_events"), "the check comes before any change")
        Results.line("store-startup-checks", "**Session timeout check**, on a database with PostgreSQL's defaults:\n\n```\n$message\n```\n")
    }

    @ParameterizedTest
    @EnumSource(AutoCreate::class)
    fun the_timeout_check_is_made_on_assert_and_on_first_use_in_every_mode(mode: AutoCreate) {
        val store = StoreOptions.builder(withoutTimeouts).databaseSchemaName(SCHEMA).autoCreate(mode).buildStore()
        assertThrows(SessionTimeoutNotConfiguredException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
        assertThrows(SessionTimeoutNotConfiguredException::class.java) { store.storage.ensureEventStorageExists() }
        assertThrows(SessionTimeoutNotConfiguredException::class.java) { store.advanced.fetchEventStoreStatistics() }
        assertFalse(StoreTesting.relationExists(withTimeout, SCHEMA, "mt_events"))
    }

    @Test
    fun the_servers_idle_in_transaction_session_timeout_satisfies_the_check() {
        StoreOptions.builder(withTimeout).databaseSchemaName(SCHEMA).buildStore().storage.applyAllConfiguredChangesToDatabase()
    }

    @Test
    fun a_tcp_user_timeout_on_the_connection_satisfies_the_check() {
        val tcp = TestDataSource(extra = mapOf("options" to "-c tcp_user_timeout=30000"))
        StoreOptions.builder(tcp).databaseSchemaName(SCHEMA).buildStore().storage.applyAllConfiguredChangesToDatabase()
    }

    @Test
    fun martens_own_retry_rules_need_neither_timeout() {
        val store = StoreOptions.builder(withoutTimeouts).databaseSchemaName(SCHEMA)
            .resilience { it.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY) }.buildStore()
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun a_timeout_of_zero_is_a_timeout_that_is_off() {
        val options = StoreOptions.builder(NoDatabase).build()
        fun failure(idle: String?, tcp: String?) = StartupChecks.sessionTimeoutFailure(StartupChecks.Findings(idle, tcp, emptyList()), options)
        assertTrue(failure("0", "0")!!.contains("0 (disabled)"))
        assertTrue(failure(null, null)!!.contains("not available"))
        assertNull(failure("30s", "0"))
        assertNull(failure("0", "30000"))
    }

    // ---------------------------------------------------------------- check 2: the shared database

    private fun store(configure: (EventStoreOptions.Builder) -> Unit = {}) =
        StoreOptions.builder(withTimeout).databaseSchemaName(SCHEMA).storeName("orders").events(configure).buildStore()

    /** `mt_quick_append_events` as another store left it, with [parameters] and [result]; the body does not matter. */
    private fun anotherStoresAppendFunction(parameters: String, result: String = "bigint[]") {
        withTimeout.connection.use { conn ->
            conn.createStatement().use { it.execute("create schema if not exists store_startup") }
            val ddl = StringBuilder("create function store_startup.mt_quick_append_events(").append(parameters).append(") returns ").append(result)
                .append(" language sql as 'select null::").append(result).append("'")
            conn.createStatement().use { it.execute(ddl.toString()) } // sql-gate: DDL written in this test from literals
        }
    }

    private fun appendFunctionArguments(): String = withTimeout.connection.use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("select pg_get_function_identity_arguments(p.oid) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = 'store_startup' and p.proname = 'mt_quick_append_events'").use { rs ->
                rs.next(); rs.getString(1)
            }
        }
    }

    private fun assertRefused(store: DocumentStore, vararg expectedInMessage: String): String {
        val before = appendFunctionArguments()
        val onApply = assertThrows(SharedDatabaseMismatchException::class.java) { store.storage.applyAllConfiguredChangesToDatabase() }
        val onAssert = assertThrows(SharedDatabaseMismatchException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
        assertThrows(SharedDatabaseMismatchException::class.java) { store.storage.ensureEventStorageExists() }
        assertEquals(onApply.message, onAssert.message)
        val message = onApply.message!!
        for (expected in expectedInMessage) assertTrue(message.contains(expected)) { expected + " is not in the message:\n" + message }
        assertTrue(message.contains("store_startup.mt_quick_append_events"), message)
        assertEquals(before, appendFunctionArguments(), "the other store's function is left as it was")
        assertFalse(StoreTesting.relationExists(withTimeout, SCHEMA, "mt_events"), "and nothing else was created")
        return message
    }

    @Test
    fun another_append_mode_is_refused_naming_the_append_mode() {
        // Rich and Quick append create the function without the timestamps parameter (measured by the interop harness)
        anotherStoresAppendFunction(GUID_HEAD + ", expected_version bigint")
        val message = assertRefused(store(), "Events.AppendMode = EventAppendMode.QuickWithServerTimestamps")
        assertFalse(message.contains("EnableBigIntEvents"), message)
        Results.line("store-startup-checks", "**Shared database check**, against a schema whose append function was created in Rich or Quick mode:\n\n```\n$message\n```\n")
    }

    @Test
    fun integer_events_are_refused_naming_enable_big_int_events() {
        anotherStoresAppendFunction(GUID_HEAD + ", timestamps timestamp with time zone[], expected_version integer", "integer[]")
        val message = assertRefused(store(), "Events.EnableBigIntEvents = true")
        assertFalse(message.contains("AppendMode"), message)
        Results.line("store-startup-checks", "**Shared database check**, against `EnableBigIntEvents = false`:\n\n```\n$message\n```\n")
    }

    @Test
    fun other_event_metadata_is_refused_naming_each_metadata_setting_that_differs() {
        anotherStoresAppendFunction(
            GUID_HEAD + ", causation_ids character varying[], correlation_ids character varying[], headers jsonb[], user_names character varying[], " +
                "timestamps timestamp with time zone[], expected_version bigint",
        )
        val message = assertRefused(
            store(), "Events.MetadataConfig", "CorrelationIdEnabled = false", "CausationIdEnabled = false", "HeadersEnabled = false", "UserNameEnabled = false",
        )
        Results.line("store-startup-checks", "**Shared database check**, against `MetadataConfig.EnableAll()` when the JVM store has no metadata:\n\n```\n$message\n```\n")
    }

    @Test
    fun metadata_the_other_store_lacks_is_named_as_the_setting_to_turn_on() {
        anotherStoresAppendFunction(GUID_HEAD + ", timestamps timestamp with time zone[], expected_version bigint")
        assertRefused(store { it.headersEnabled(true).userNameEnabled(true) }, "HeadersEnabled = true", "UserNameEnabled = true")
    }

    @Test
    fun another_stream_identity_is_refused_naming_it() {
        anotherStoresAppendFunction(
            "stream character varying, stream_type character varying, tenantid character varying, event_ids uuid[], event_types character varying[], " +
                "dotnet_types character varying[], bodies jsonb[], bdatas bytea[], timestamps timestamp with time zone[], expected_version bigint",
        )
        assertRefused(store(), "Events.StreamIdentity = StreamIdentity.AsGuid")
    }

    @Test
    fun several_differences_are_all_named() {
        anotherStoresAppendFunction(GUID_HEAD + ", headers jsonb[], expected_version integer", "integer[]")
        assertRefused(store(), "Events.AppendMode", "Events.EnableBigIntEvents = true", "HeadersEnabled = false")
    }

    @Test
    fun the_stores_own_form_passes_whoever_created_it() {
        anotherStoresAppendFunction(GUID_HEAD + ", timestamps timestamp with time zone[], expected_version bigint")
        // The body differs from the store's, so the apply replaces it: same parameters, so no other caller breaks
        store().storage.applyAllConfiguredChangesToDatabase()
        store().storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_message_says_how_to_start_over_when_no_other_store_shares_the_schema() {
        anotherStoresAppendFunction(GUID_HEAD + ", expected_version bigint")
        val message = assertRefused(store(), "completelyRemoveAll")
        assertTrue(message.contains("found:") && message.contains("expected:"), message)

        // and that way out works
        store().advanced.clean.completelyRemoveAll()
        store().storage.applyAllConfiguredChangesToDatabase()
        store().storage.assertDatabaseMatchesConfiguration()
    }

    private companion object {
        const val SCHEMA = "store_startup"
        const val GUID_HEAD = "stream uuid, stream_type character varying, tenantid character varying, event_ids uuid[], event_types character varying[], " +
            "dotnet_types character varying[], bodies jsonb[], bdatas bytea[]"
    }
}
