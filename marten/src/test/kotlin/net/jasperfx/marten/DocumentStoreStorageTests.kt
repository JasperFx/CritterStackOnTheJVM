package net.jasperfx.marten

import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.functions.Function
import net.jasperfx.weasel.migrations.DatabaseValidationException
import net.jasperfx.weasel.migrations.GlobalLockUnavailableException
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.SchemaMigrationException
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.Sequence
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The store's schema operations against PostgreSQL (#32): apply, assert, create-migration, the four AutoCreate modes,
 * ensure-on-first-use, the advisory lock, and the application's own objects. Facts adapted from Marten keep the
 * original's name, with its class in the comment above them.
 */
class DocumentStoreStorageTests {
    private val dataSource = TestDataSource()

    private fun options(autoCreate: AutoCreate = AutoCreate.CREATE_OR_UPDATE): StoreOptions.Builder =
        StoreOptions.builder(dataSource).databaseSchemaName(SCHEMA).autoCreate(autoCreate)

    private fun exists(name: String) = StoreTesting.relationExists(dataSource, SCHEMA, name)

    @BeforeEach
    fun emptySchema() = TestSchemas.drop(dataSource, SCHEMA)

    // ---------------------------------------------------------------- apply, assert, create-migration

    @Test
    fun apply_creates_the_schema_and_everything_in_it_and_then_the_database_matches() {
        val store = options().buildStore()
        assertEquals(SchemaPatchDifference.CREATE, store.storage.createMigration().difference)
        assertFalse(exists("mt_events"), "creating a migration changes nothing")

        assertEquals(SchemaPatchDifference.CREATE, store.storage.applyAllConfiguredChangesToDatabase())

        store.storage.assertDatabaseMatchesConfiguration()
        assertEquals(SchemaPatchDifference.NONE, store.storage.createMigration().difference)
        assertEquals(SchemaPatchDifference.NONE, store.storage.applyAllConfiguredChangesToDatabase(), "a second apply finds nothing to do")
        val expected = store.storage.allObjects().map { it.identifier.name.value }.sorted()
        assertEquals(expected, StoreTesting.martenObjects(dataSource, SCHEMA))
        Results.line("store-schema", "- apply created ${expected.size} objects in an empty schema; assert, create-migration and a second apply then find no difference.")
    }

    @Test
    fun assert_fails_with_the_ddl_that_would_make_the_database_match() {
        val store = options().buildStore()
        val missing = assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
        assertTrue(missing.message!!.contains("mt_events"), missing.message)
        assertFalse(exists("mt_events"), "asserting changes nothing")

        store.storage.applyAllConfiguredChangesToDatabase()
        dataSource.connection.use { conn -> conn.createStatement().use { it.execute("alter table store_storage.mt_streams drop column compacted_version") } }
        val drifted = assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
        assertTrue(drifted.message!!.contains("compacted_version"), drifted.message)
    }

    @Test
    fun an_explicit_apply_migrates_even_a_store_whose_mode_is_none() {
        // Marten's ApplyAllConfiguredChangesToDatabaseAsync: None means "never on first use", not "never when asked"
        val store = options(AutoCreate.NONE).buildStore()
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_exported_script_creates_a_database_that_matches_the_configuration() {
        // What an application hands to Flyway or Liquibase: the script alone, run by something else
        val store = options(AutoCreate.NONE).buildStore()
        val script = store.storage.toDatabaseScript()
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute("create schema store_storage") }
            conn.createStatement().use { it.execute(script) } // sql-gate: the store's own exported DDL
        }
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // ---------------------------------------------------------------- Marten's apply_all_changes_with_auto_create_override

    @Test
    fun a_create_or_update_override_migrates_a_create_only_store() {
        createEventTablesWithoutTheCompactedVersionAsync()
        val store = options(AutoCreate.CREATE_ONLY).buildStore()

        store.storage.applyAllConfiguredChangesToDatabase(AutoCreate.CREATE_OR_UPDATE)

        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun a_create_only_override_is_not_overruled_by_a_create_or_update_store() {
        createEventTablesWithoutTheCompactedVersionAsync()
        val store = options(AutoCreate.CREATE_OR_UPDATE).buildStore()

        assertThrows(SchemaMigrationException::class.java) { store.storage.applyAllConfiguredChangesToDatabase(AutoCreate.CREATE_ONLY) }

        // Nothing was altered: the column is still missing.
        assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
    }

    /** An event store created earlier, before a column existed: bringing it up to date takes an `alter table … add column`. */
    private fun createEventTablesWithoutTheCompactedVersionAsync() {
        options().buildStore().storage.applyAllConfiguredChangesToDatabase()
        dataSource.connection.use { conn -> conn.createStatement().use { it.execute("alter table store_storage.mt_streams drop column compacted_version") } }
    }

    // ---------------------------------------------------------------- ensure on first use, per AutoCreate mode

    @Test
    fun under_none_the_first_use_never_touches_the_schema() {
        val store = options(AutoCreate.NONE).buildStore()
        store.storage.ensureEventStorageExists()
        assertFalse(exists("mt_events"), "AutoCreate.NONE creates nothing on first use")
        assertEquals(emptyList<String>(), StoreTesting.martenObjects(dataSource, SCHEMA))
    }

    @ParameterizedTest
    @EnumSource(value = AutoCreate::class, names = ["ALL", "CREATE_OR_UPDATE", "CREATE_ONLY"])
    fun the_first_use_creates_what_the_event_store_needs(mode: AutoCreate) {
        val store = options(mode).buildStore()
        store.storage.ensureEventStorageExists()
        for (name in listOf("mt_streams", "mt_events", "mt_event_progression", "mt_events_sequence", "mt_doc_deadletterevent")) assertTrue(exists(name), name)
        assertTrue(StoreTesting.martenObjects(dataSource, SCHEMA).contains("mt_quick_append_events"))
        // the feature the event store depends on came with it; the system functions are their own feature, used on their own
        assertEquals(1L, StoreTesting.appendEvents(store.options, java.util.UUID.randomUUID(), 1), "the function the store created appends")
    }

    @ParameterizedTest
    @EnumSource(value = AutoCreate::class, names = ["ALL", "CREATE_OR_UPDATE"])
    fun the_first_use_updates_an_older_schema_in_place(mode: AutoCreate) {
        createEventTablesWithoutTheCompactedVersionAsync()
        val store = options(mode).buildStore()
        store.storage.ensureEventStorageExists()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun under_create_only_the_first_use_refuses_to_change_what_exists() {
        createEventTablesWithoutTheCompactedVersionAsync()
        val store = options(AutoCreate.CREATE_ONLY).buildStore()
        val refused = assertThrows(SchemaMigrationException::class.java) { store.storage.ensureEventStorageExists() }
        assertTrue(refused.message!!.contains("mt_streams"), refused.message)
        assertThrows(DatabaseValidationException::class.java) { store.storage.assertDatabaseMatchesConfiguration() }
    }

    @Test
    fun the_storage_is_checked_once_per_store_and_again_after_everything_is_removed() {
        val store = options().buildStore()
        store.storage.ensureEventStorageExists()
        val after = dataSource.opened.get()
        repeat(5) { store.storage.ensureEventStorageExists() }
        assertEquals(after, dataSource.opened.get(), "a checked feature costs no connection and no round trip")

        // A second store keeps its own record: nothing is shared through a static
        val second = options().buildStore()
        second.storage.ensureEventStorageExists()
        assertTrue(dataSource.opened.get() > after, "the second store checked for itself")

        store.advanced.clean.completelyRemoveAll()
        assertFalse(exists("mt_events"))
        store.storage.ensureEventStorageExists()
        assertTrue(exists("mt_events"), "removing everything resets the record, so the next use creates it again")
    }

    // ---------------------------------------------------------------- name length

    @Test
    fun a_name_longer_than_the_servers_limit_is_refused_before_anything_is_created() {
        val store = options().nameDataLength(20).buildStore()
        val refused = assertThrows(IllegalArgumentException::class.java) { store.storage.applyAllConfiguredChangesToDatabase() }
        assertTrue(refused.message!!.contains("longer than 19 characters"), refused.message)
        assertFalse(exists("mt_streams"))
    }

    // ---------------------------------------------------------------- the advisory lock

    @Test
    fun apply_waits_for_the_stores_advisory_lock_and_gives_up_after_the_configured_wait() {
        val store = options().storeName("lock-waiter").applyChangesLockTimeout(Duration.ofMillis(400)).buildStore()
        dataSource.connection.use { holder ->
            lock(holder, store.options.applyChangesLockId)
            val started = System.nanoTime()
            val refused = assertThrows(GlobalLockUnavailableException::class.java) { store.storage.applyAllConfiguredChangesToDatabase() }
            val waitedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(waitedMs >= 400, "waited $waitedMs ms")
            assertTrue(refused.message!!.contains("global lock"), refused.message)
            assertFalse(exists("mt_events"), "nothing is applied without the lock")
        }
    }

    @Test
    fun apply_goes_ahead_as_soon_as_the_lock_is_released() {
        val store = options().storeName("lock-waiter").applyChangesLockTimeout(Duration.ofSeconds(20)).buildStore()
        val holder = dataSource.connection
        try {
            lock(holder, store.options.applyChangesLockId)
            val applying = CompletableFuture.supplyAsync { store.storage.applyAllConfiguredChangesToDatabase() }
            Thread.sleep(300)
            assertFalse(applying.isDone, "the apply waits while another session holds the lock")
            holder.close()
            assertEquals(SchemaPatchDifference.CREATE, applying.get(15, TimeUnit.SECONDS))
        } finally {
            if (!holder.isClosed) holder.close()
        }
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun a_store_with_another_name_is_not_held_up_by_this_stores_lock() {
        val first = options().storeName("orders").buildStore()
        val second = options().storeName("billing").applyChangesLockTimeout(Duration.ofMillis(200)).buildStore()
        dataSource.connection.use { holder ->
            lock(holder, first.options.applyChangesLockId)
            second.storage.applyAllConfiguredChangesToDatabase() // would throw after 200 ms if the ids were the same
        }
        second.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun two_default_stores_share_martens_lock_id_so_one_waits_for_the_other() {
        // As two .NET Marten stores do: 4004 for both. Their applies run one after the other, and both succeed.
        val store = options().applyChangesLockTimeout(Duration.ofMillis(300)).buildStore()
        dataSource.connection.use { holder ->
            lock(holder, AdvisoryLockIds.MARTEN_APPLY_CHANGES)
            assertThrows(GlobalLockUnavailableException::class.java) { store.storage.applyAllConfiguredChangesToDatabase() }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
    }

    private fun lock(conn: java.sql.Connection, id: Int) {
        conn.prepareStatement("select pg_advisory_lock(?)").use { ps -> ps.setLong(1, id.toLong()); ps.execute() }
    }

    // ---------------------------------------------------------------- Marten's adding_custom_schema_objects

    @Test
    fun build_a_table() {
        val table = Table(DbObjectName(Identifier.of(SCHEMA), Identifier.of("adding_custom_schema_objects")))
        table.addColumn("name", "varchar").asPrimaryKey()
        val store = options().addSchemaObject(table).buildStore()

        store.storage.applyAllConfiguredChangesToDatabase()

        assertTrue(exists("adding_custom_schema_objects"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun create_a_function() {
        val function = Function(
            DbObjectName(Identifier.of(SCHEMA), Identifier.of("iif")),
            // Written the way pg_get_functiondef prints it, as Marten's own function sources are, so that the
            // comparison after canonicalization finds no difference.
            "CREATE OR REPLACE FUNCTION store_storage.iif(condition boolean, true_result text, false_result text) RETURNS text LANGUAGE sql IMMUTABLE AS\n" +
                "\$function\$\nselect case when condition then true_result else false_result end\n\n\$function\$;\n",
        )
        val store = options().addSchemaObject(function).buildStore()

        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(1L, StoreTesting.scalarLong(dataSource, "select count(*) from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = ? and p.proname = 'iif'", SCHEMA))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun create_a_sequence() {
        val sequence = Sequence(DbObjectName(Identifier.of(SCHEMA), Identifier.of("banana_seq")))
        val store = options().addSchemaObject(sequence).buildStore()

        store.storage.applyAllConfiguredChangesToDatabase()

        assertTrue(exists("banana_seq"))
        assertEquals(1L, StoreTesting.scalarLong(dataSource, "select nextval('store_storage.banana_seq')"))
    }

    private companion object {
        const val SCHEMA = "store_storage"
    }
}
