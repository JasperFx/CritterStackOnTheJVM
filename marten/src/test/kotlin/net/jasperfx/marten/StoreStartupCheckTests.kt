package net.jasperfx.marten

import net.jasperfx.events.EventAppendMode
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.migrations.DatabaseValidationException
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The store's startup check (#32) with the message it fails with, and what a store does about an append function in
 * another form, which was the second check until #43.
 *
 * 1. The session timeout: the default retry rules need `idle_in_transaction_session_timeout` on the server or
 *    `tcp_user_timeout` on the connection.
 * 2. The shared database: `mt_quick_append_events` in another form than the store's own means another store with
 *    different event settings shares the schema, or this store's own settings changed. It is no longer refused
 *    (#43): the store's migration replaces the function, as Marten's does. The forms here are written by hand, as
 *    Marten 10 creates them for each setting; the interop harness repeats it against what released .NET Marten
 *    really creates (`SharedDatabaseCheckTests`).
 */
class StoreStartupCheckTests {
    private val withTimeout = TestDataSource()
    private val withoutTimeouts = TestDataSource(extra = TestDataSource.WITHOUT_TIMEOUTS)

    @BeforeEach
    fun emptySchema() = TestSchemas.drop(withTimeout, SCHEMA)

    // ---------------------------------------------------------------- the session timeout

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

    // ---------------------------------------------------------------- a function in another form: migrated, not refused (#43)

    private fun store(observer: StoreObserver = StoreObserver.NONE, configure: (EventStoreOptions.Builder) -> Unit = {}) =
        StoreOptions.builder(withTimeout).databaseSchemaName(SCHEMA).storeName("orders").observer(observer).events(configure).buildStore()

    /** What the store's observer is told about the append functions its migrations replaced. */
    private class Replacements : StoreObserver {
        val told = CopyOnWriteArrayList<Pair<String, String>>()

        override fun eventAppendFunctionReplaced(found: String, expected: String) {
            told += found to expected
        }
    }

    /** `mt_quick_append_events` as another store left it, with [parameters] and [result]; the body does not matter. */
    private fun anotherStoresAppendFunction(parameters: String, result: String = "bigint[]") {
        withTimeout.connection.use { conn ->
            conn.createStatement().use { it.execute("create schema if not exists store_startup") }
            val ddl = StringBuilder("create function store_startup.mt_quick_append_events(").append(parameters).append(") returns ").append(result)
                .append(" language sql as 'select null::").append(result).append("'")
            conn.createStatement().use { it.execute(ddl.toString()) } // sql-gate: DDL written in this test from literals
        }
    }

    private fun appendFunctionCount(): Int = withTimeout.connection.use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("select count(*) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = 'store_startup' and p.proname = 'mt_quick_append_events'").use { rs ->
                rs.next(); rs.getInt(1)
            }
        }
    }

    private fun appendFunctionArguments(): String = withTimeout.connection.use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("select pg_get_function_identity_arguments(p.oid) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = 'store_startup' and p.proname = 'mt_quick_append_events'").use { rs ->
                rs.next(); rs.getString(1)
            }
        }
    }

    /**
     * The store finds the function in another form, reports it on assert, replaces it on apply, and is then at home:
     * one function of the name, in its own form.
     */
    private fun assertMigrated(store: DocumentStore) {
        val before = appendFunctionArguments()
        val drift = assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
        assertTrue(drift.message.contains("store_startup.mt_quick_append_events"), drift.message)
        assertEquals(before, appendFunctionArguments(), "an assert changes nothing")

        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
        assertEquals(1, appendFunctionCount(), "the other form is gone")
        assertEquals(QuickAppendSignature.expected(store.options.events).arguments, appendFunctionArguments())
    }

    @Test
    fun a_function_of_another_append_mode_is_replaced() {
        // Rich and Quick append create the function without the timestamps parameter (measured by the interop harness)
        anotherStoresAppendFunction(GUID_HEAD + ", expected_version bigint")
        assertMigrated(store())
    }

    @Test
    fun a_function_of_integer_events_is_replaced() {
        anotherStoresAppendFunction(GUID_HEAD + ", timestamps timestamp with time zone[], expected_version integer", "integer[]")
        assertMigrated(store())
    }

    @Test
    fun a_function_with_other_event_metadata_is_replaced() {
        anotherStoresAppendFunction(
            GUID_HEAD + ", causation_ids character varying[], correlation_ids character varying[], headers jsonb[], user_names character varying[], " +
                "timestamps timestamp with time zone[], expected_version bigint",
        )
        assertMigrated(store())
    }

    @Test
    fun a_function_without_the_metadata_this_store_has_is_replaced() {
        anotherStoresAppendFunction(GUID_HEAD + ", timestamps timestamp with time zone[], expected_version bigint")
        assertMigrated(store { it.headersEnabled(true).userNameEnabled(true) })
    }

    @Test
    fun a_function_of_the_other_stream_identity_is_replaced_on_a_schema_with_no_tables() {
        anotherStoresAppendFunction(
            "stream character varying, stream_type character varying, tenantid character varying, event_ids uuid[], event_types character varying[], " +
                "dotnet_types character varying[], bodies jsonb[], bdatas bytea[], timestamps timestamp with time zone[], expected_version bigint",
        )
        assertMigrated(store())
    }

    @Test
    fun the_first_use_replaces_a_function_in_another_form() {
        anotherStoresAppendFunction(GUID_HEAD + ", headers jsonb[], expected_version integer", "integer[]")
        val store = store()
        store.storage.ensureEventStorageExists()
        assertEquals(1, appendFunctionCount())
        assertEquals(QuickAppendSignature.expected(store.options.events).arguments, appendFunctionArguments())
        // the first use migrates the event storage only; an apply of the rest then finds the function at home
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
        assertEquals(1, appendFunctionCount())
    }

    @Test
    fun two_forms_another_store_left_are_both_replaced_by_the_one() {
        anotherStoresAppendFunction(GUID_HEAD + ", expected_version bigint")
        anotherStoresAppendFunction(GUID_HEAD + ", headers jsonb[], timestamps timestamp with time zone[], expected_version bigint")
        assertEquals(2, appendFunctionCount())
        val store = store()
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
        assertEquals(1, appendFunctionCount())
    }

    @Test
    fun the_assert_says_which_dotnet_settings_give_this_stores_form() {
        anotherStoresAppendFunction(GUID_HEAD + ", headers jsonb[], expected_version integer", "integer[]")
        val store = store()
        val drift = assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
        val message = drift.message
        for (expected in listOf(
            "Configuration to Schema Validation for Database",
            "Store 'orders' found store_startup.mt_quick_append_events in another form than its own",
            "found:    ($GUID_HEAD, headers jsonb[], expected_version integer) returns integer[]",
            "expected: (" + QuickAppendSignature.expected(store.options.events).arguments + ") returns bigint[]",
            "Events.AppendMode = EventAppendMode.QuickWithServerTimestamps",
            "Events.EnableBigIntEvents = true",
            "HeadersEnabled = false",
            "fails its appends until it migrates the function back",
        )) {
            assertTrue(message.contains(expected), "expected <$expected> in:\n$message")
        }
        Results.line("store-startup-checks", "**A function in another form**, what the assert adds to weasel's message:\n\n```\n" +
            message.substringAfter("Store 'orders'", "").let { "Store 'orders'$it" } + "\n```\n")
    }

    @Test
    fun the_assert_of_a_store_under_quick_names_the_quick_mode() {
        // the default mode's form, found by a store under Quick: the other way round
        anotherStoresAppendFunction("$GUID_HEAD, timestamps timestamp with time zone[], expected_version bigint")
        val store = store { it.appendMode(EventAppendMode.QUICK) }
        val message = assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }.message
        for (expected in listOf(
            "found:    ($GUID_HEAD, timestamps timestamp with time zone[], expected_version bigint) returns bigint[]",
            "expected: ($GUID_HEAD, expected_version bigint) returns bigint[]",
            "Events.AppendMode = EventAppendMode.Quick (the function found takes a timestamps parameter, as QuickWithServerTimestamps creates it)",
        )) {
            assertTrue(message.contains(expected), "expected <$expected> in:\n$message")
        }
        assertFalse(message.contains("EnableBigIntEvents"), message)

        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals("$GUID_HEAD, expected_version bigint", appendFunctionArguments())
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_assert_of_a_store_at_home_has_no_note() {
        val store = store()
        val drift = assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
        assertFalse(drift.message.contains("in another form"), "nothing exists yet, so nothing is in another form: " + drift.message)
    }

    @Test
    fun the_observer_is_told_once_when_an_apply_replaces_another_form() {
        anotherStoresAppendFunction(GUID_HEAD + ", headers jsonb[], expected_version integer", "integer[]")
        val observer = Replacements()
        val store = store(observer)

        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals(
            listOf("$GUID_HEAD, headers jsonb[], expected_version integer" to QuickAppendSignature.expected(store.options.events).arguments),
            observer.told.toList(),
        )

        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.ensureEventStorageExists()
        assertEquals(1, observer.told.size, "once: nothing was replaced after that")
    }

    @Test
    fun the_observer_is_told_when_the_first_use_replaces_another_form() {
        anotherStoresAppendFunction(GUID_HEAD + ", expected_version bigint")
        val observer = Replacements()
        store(observer).storage.ensureEventStorageExists()
        assertEquals(listOf("$GUID_HEAD, expected_version bigint"), observer.told.map { it.first })
    }

    @Test
    fun the_observer_hears_every_form_found() {
        anotherStoresAppendFunction(GUID_HEAD + ", expected_version bigint")
        anotherStoresAppendFunction(GUID_HEAD + ", headers jsonb[], expected_version bigint")
        val observer = Replacements()
        store(observer).storage.applyAllConfiguredChangesToDatabase()
        val found = observer.told.single().first.split("; ").sorted()
        assertEquals(listOf("$GUID_HEAD, expected_version bigint", "$GUID_HEAD, headers jsonb[], expected_version bigint"), found)
    }

    @Test
    fun the_observer_is_not_told_of_a_schema_it_creates_or_of_a_body_that_differed() {
        val created = Replacements()
        store(created).storage.applyAllConfiguredChangesToDatabase()
        assertTrue(created.told.isEmpty(), "the function was created, not replaced")

        TestSchemas.drop(withTimeout, SCHEMA)
        anotherStoresAppendFunction(GUID_HEAD + ", timestamps timestamp with time zone[], expected_version bigint")
        val sameForm = Replacements()
        store(sameForm).storage.applyAllConfiguredChangesToDatabase()
        assertTrue(sameForm.told.isEmpty(), "the parameters are the store's own: no caller's form is gone")
        store().storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_stores_own_form_passes_whoever_created_it() {
        anotherStoresAppendFunction(GUID_HEAD + ", timestamps timestamp with time zone[], expected_version bigint")
        // The body differs from the store's, so the apply replaces it: same parameters, so no other caller breaks
        store().storage.applyAllConfiguredChangesToDatabase()
        store().storage.assertDatabaseMatchesConfiguration()
    }

    private companion object {
        const val SCHEMA = "store_startup"
        const val GUID_HEAD = "stream uuid, stream_type character varying, tenantid character varying, event_ids uuid[], event_types character varying[], " +
            "dotnet_types character varying[], bodies jsonb[], bdatas bytea[]"
    }
}
