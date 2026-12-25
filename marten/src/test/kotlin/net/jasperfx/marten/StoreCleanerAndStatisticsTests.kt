package net.jasperfx.marten

import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.TenantIdStyle
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The store-level calls the event store's tests need (#32): cleaning and the event store statistics. Adapted from
 * Marten's `EventSourcingTests.event_statistics`, `EventSourcingTests.delete_single_event_stream` and
 * `CoreTests.DocumentCleanerTests`; a fact that has an original keeps its name.
 *
 * Events are seeded through the store's own `mt_quick_append_events`, called as .NET Marten calls it
 * (`StoreTesting.appendEvents`), so that a test can write under any tenant; the store's own append is
 * `session.events`.
 */
class StoreCleanerAndStatisticsTests : OneOffConfigurationsContext(SCHEMA) {
    private val dataSource = TestDataSource()
    private var built = false

    /**
     * A store of this test, under the store's default AutoCreate rule unless [configure] says otherwise. The first
     * one of a test starts on an empty schema; a second one keeps what the first made.
     */
    private fun store(configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore {
        val first = !built
        built = true
        return storeOptions(first) { it.autoCreate(AutoCreate.CREATE_OR_UPDATE); configure(it) }
    }

    private fun count(sql: String, vararg parameters: Any?) = StoreTesting.scalarLong(dataSource, sql, *parameters)

    // ---------------------------------------------------------------- event_statistics

    @Test
    fun fetch_from_empty_store() {
        val statistics = store().advanced.fetchEventStoreStatistics()

        assertEquals(0, statistics.eventCount)
        assertEquals(0, statistics.streamCount)
        assertEquals(1, statistics.eventSequenceNumber, "a sequence that was never used reports its start value")
    }

    @Test
    fun fetch_from_non_empty_event_store() {
        val store = store()
        store.storage.ensureEventStorageExists()
        StoreTesting.appendEvents(store.options, UUID.randomUUID(), 5)
        StoreTesting.appendEvents(store.options, UUID.randomUUID(), 5)
        StoreTesting.appendEvents(store.options, UUID.randomUUID(), 5)
        StoreTesting.appendEvents(store.options, UUID.randomUUID(), 5)

        val statistics = store.advanced.fetchEventStoreStatistics()

        assertEquals(20, statistics.eventCount)
        assertEquals(4, statistics.streamCount)
        assertEquals(20, statistics.eventSequenceNumber)
    }

    @Test
    fun statistics_are_zero_when_the_event_tables_are_not_there() {
        // marten#5511: under AutoCreate.None nothing creates the tables, and an event store with no tables has no events
        val statistics = store { it.autoCreate(AutoCreate.NONE) }.advanced.fetchEventStoreStatistics()
        assertEquals(0, statistics.eventCount)
        assertEquals(0, statistics.streamCount)
        assertEquals(0, statistics.eventSequenceNumber)
    }

    // ---------------------------------------------------------------- DocumentCleanerTests

    @Test
    fun delete_all_event_data() {
        val store = store()
        store.storage.ensureEventStorageExists()
        StoreTesting.appendEvents(store.options, UUID.randomUUID(), 3)
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute("insert into store_cleaning.mt_event_progression (name, last_seq_id) values ('Totals:All', 3)") }
        }

        store.advanced.clean.deleteAllEventData()

        assertEquals(0, count("select count(*) from store_cleaning.mt_events"))
        assertEquals(0, count("select count(*) from store_cleaning.mt_streams"))
        assertEquals(0, count("select count(*) from store_cleaning.mt_event_progression"), "the daemon's progress goes with the events")
        StoreTesting.appendEvents(store.options, UUID.randomUUID(), 1)
        assertEquals(1, count("select max(seq_id) from store_cleaning.mt_events"), "the event sequence starts again at 1")
    }

    @Test
    fun delete_all_event_data_creates_the_storage_first_and_never_under_none() {
        store().advanced.clean.deleteAllEventData()
        assertTrue(StoreTesting.relationExists(dataSource, SCHEMA, "mt_events"), "as Marten does: the storage is ensured, then emptied")

        TestSchemas.drop(dataSource, SCHEMA)
        store { it.autoCreate(AutoCreate.NONE) }.advanced.clean.deleteAllEventData()
        assertFalse(StoreTesting.relationExists(dataSource, SCHEMA, "mt_events"), "with no tables there is nothing to delete, and that is not an error")
    }

    @Test
    fun completely_remove_everything() {
        val extra = Table(DbObjectName(Identifier.of(SCHEMA), Identifier.of("application_table")))
        extra.addColumn("id", "uuid").asPrimaryKey()
        val store = store { it.addSchemaObject(extra) }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertTrue(StoreTesting.martenObjects(dataSource, SCHEMA).isNotEmpty())

        store.advanced.clean.completelyRemoveAll()

        assertEquals(emptyList<String>(), StoreTesting.martenObjects(dataSource, SCHEMA), "no mt_ table, function or sequence is left")
        assertFalse(StoreTesting.relationExists(dataSource, SCHEMA, "application_table"), "the objects registered on the store go too")

        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun completely_remove_everything_covers_a_separate_events_schema_and_leaves_other_objects_alone() {
        val store = store { it.events { e -> e.databaseSchemaName("store_cleaning_events") } }
        TestSchemas.drop(dataSource, "store_cleaning_events")
        store.storage.applyAllConfiguredChangesToDatabase()
        dataSource.connection.use { conn -> conn.createStatement().use { it.execute("create table store_cleaning.not_martens (id int)") } }

        store.advanced.clean.completelyRemoveAll()

        assertEquals(emptyList<String>(), StoreTesting.martenObjects(dataSource, SCHEMA))
        assertEquals(emptyList<String>(), StoreTesting.martenObjects(dataSource, "store_cleaning_events"))
        assertTrue(StoreTesting.relationExists(dataSource, SCHEMA, "not_martens"), "only mt_ objects are removed")
        TestSchemas.drop(dataSource, "store_cleaning_events")
    }

    // ---------------------------------------------------------------- delete_single_event_stream

    @Test
    fun delete_stream_by_guid_id() {
        val store = store()
        store.storage.ensureEventStorageExists()
        val stream1 = UUID.randomUUID()
        val stream2 = UUID.randomUUID()
        StoreTesting.appendEvents(store.options, stream1, 3)
        StoreTesting.appendEvents(store.options, stream2, 3)

        store.advanced.clean.deleteSingleEventStream(stream1)

        assertEquals(0, count("select count(*) from store_cleaning.mt_events where stream_id = ?", stream1))
        assertEquals(0, count("select count(*) from store_cleaning.mt_streams where id = ?", stream1))
        assertEquals(3, count("select count(*) from store_cleaning.mt_events where stream_id = ?", stream2))
        assertEquals(1, count("select count(*) from store_cleaning.mt_streams where id = ?", stream2))
    }

    @Test
    fun delete_stream_by_guid_id_conjoined_tenancy() {
        val store = store { it.events { e -> e.tenancyStyle(TenancyStyle.CONJOINED) } }
        store.storage.ensureEventStorageExists()
        val stream = UUID.randomUUID()
        StoreTesting.appendEvents(store.options, stream, 3, "one")
        StoreTesting.appendEvents(store.options, stream, 2, "two")

        store.advanced.clean.deleteSingleEventStream(stream, "one")

        assertEquals(0, count("select count(*) from store_cleaning.mt_events where stream_id = ? and tenant_id = 'one'", stream))
        assertEquals(0, count("select count(*) from store_cleaning.mt_streams where id = ? and tenant_id = 'one'", stream))
        assertEquals(2, count("select count(*) from store_cleaning.mt_events where stream_id = ? and tenant_id = 'two'", stream), "the other tenant's stream with the same id stays")
        assertEquals(1, count("select count(*) from store_cleaning.mt_streams where id = ? and tenant_id = 'two'", stream))
    }

    @Test
    fun delete_stream_by_guid_id_conjoined_tenancy_with_no_tenant_id() {
        val store = store { it.events { e -> e.tenancyStyle(TenancyStyle.CONJOINED) } }
        store.storage.ensureEventStorageExists()
        val stream = UUID.randomUUID()
        val other = UUID.randomUUID()
        StoreTesting.appendEvents(store.options, stream, 3, "one")
        StoreTesting.appendEvents(store.options, stream, 2, "two")
        StoreTesting.appendEvents(store.options, other, 2, "one")

        store.advanced.clean.deleteSingleEventStream(stream)

        assertEquals(0, count("select count(*) from store_cleaning.mt_events where stream_id = ?", stream), "with no tenant the stream goes in every tenant that has it")
        assertEquals(0, count("select count(*) from store_cleaning.mt_streams where id = ?", stream))
        assertEquals(2, count("select count(*) from store_cleaning.mt_events where stream_id = ?", other))
    }

    @Test
    fun delete_stream_by_string_key() {
        val store = store { it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) } }
        store.storage.ensureEventStorageExists()
        StoreTesting.appendEvents(store.options, "one", 3)
        StoreTesting.appendEvents(store.options, "two", 3)

        store.advanced.clean.deleteSingleEventStream("one")

        assertEquals(0, count("select count(*) from store_cleaning.mt_events where stream_id = 'one'"))
        assertEquals(0, count("select count(*) from store_cleaning.mt_streams where id = 'one'"))
        assertEquals(3, count("select count(*) from store_cleaning.mt_events where stream_id = 'two'"))
    }

    @Test
    fun delete_stream_by_string_key_multi_tenanted() {
        val store = store { it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING).tenancyStyle(TenancyStyle.CONJOINED) } }
        store.storage.ensureEventStorageExists()
        StoreTesting.appendEvents(store.options, "one", 3, "one")
        StoreTesting.appendEvents(store.options, "one", 3, "two")

        store.advanced.clean.deleteSingleEventStream("one", "one")

        assertEquals(0, count("select count(*) from store_cleaning.mt_events where stream_id = 'one' and tenant_id = 'one'"))
        assertEquals(3, count("select count(*) from store_cleaning.mt_events where stream_id = 'one' and tenant_id = 'two'"))
    }

    @Test
    fun the_stream_id_must_be_of_the_stores_stream_identity() {
        val guids = store()
        assertThrows(IllegalArgumentException::class.java) { guids.advanced.clean.deleteSingleEventStream("a-key") }
        val strings = store { it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) } }
        assertThrows(IllegalArgumentException::class.java) { strings.advanced.clean.deleteSingleEventStream(UUID.randomUUID()) }
    }

    @Test
    fun a_stream_key_is_a_bound_value_and_never_sql() {
        // Marten's injection regression for stream keys (issue #1): a stored key is untrusted
        val store = store { it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) } }
        store.storage.ensureEventStorageExists()
        val hostile = "x'; drop table store_cleaning.mt_events; --"
        StoreTesting.appendEvents(store.options, hostile, 2)
        StoreTesting.appendEvents(store.options, "kept", 2)

        store.advanced.clean.deleteSingleEventStream(hostile)

        assertTrue(StoreTesting.relationExists(dataSource, SCHEMA, "mt_events"))
        assertEquals(2, count("select count(*) from store_cleaning.mt_events"))
        assertEquals(0, count("select count(*) from store_cleaning.mt_streams where id = ?", hostile))
    }

    // ---------------------------------------------------------------- tenant_id_style_on_admin_operations

    @Test
    fun delete_single_event_stream_matches_the_corrected_tenant_id() {
        val store = store { it.tenantIdStyle(TenantIdStyle.FORCE_UPPER_CASE).events { e -> e.tenancyStyle(TenancyStyle.CONJOINED) } }
        store.storage.ensureEventStorageExists()
        val stream = UUID.randomUUID()
        // what a session of this store writes: the tenant id as the style corrects it
        StoreTesting.appendEvents(store.options, stream, 2, store.options.maybeCorrectTenantId("acme"))

        store.advanced.clean.deleteSingleEventStream(stream, "acme")

        assertEquals(0, count("select count(*) from store_cleaning.mt_streams where id = ?", stream), "the admin call corrects the tenant id as every other boundary does")
    }

    @Test
    fun a_tenant_id_is_a_bound_value_and_never_sql() {
        val store = store { it.events { e -> e.tenancyStyle(TenancyStyle.CONJOINED) } }
        store.storage.ensureEventStorageExists()
        val stream = UUID.randomUUID()
        val hostile = "t'; drop table store_cleaning.mt_streams cascade; --"
        StoreTesting.appendEvents(store.options, stream, 1, hostile)

        store.advanced.clean.deleteSingleEventStream(stream, hostile)

        assertTrue(StoreTesting.relationExists(dataSource, SCHEMA, "mt_streams"))
        assertEquals(0, count("select count(*) from store_cleaning.mt_streams where id = ?", stream))
    }

    companion object {
        const val SCHEMA = "store_cleaning"
    }
}
