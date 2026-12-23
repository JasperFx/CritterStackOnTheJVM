package net.jasperfx.marten

import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.functions.Function
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.Sequence
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * The event store's schema objects as the store's settings shape them (#32). No database: the model and the DDL export
 * need none. That the objects are Marten's, column for column, is the interop harness's schema parity check
 * (`SchemaParityTests`, against what released .NET Marten creates); this pins how each setting changes them.
 */
class EventStoreSchemaTests {
    private fun store(configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore =
        StoreOptions.builder(NoDatabase).also(configure).buildStore()

    private fun DocumentStore.table(name: String): Table = storage.allObjects().filterIsInstance<Table>().first { it.identifier.name.value == name }
    private fun DocumentStore.function(name: String): Function = storage.allObjects().filterIsInstance<Function>().first { it.identifier.name.value == name }
    private fun indexColumns(table: Table, name: String): List<String> = (table.indexFor(name) as IndexDefinition).columns.toList()
    private fun names(objects: List<SchemaObject>) = objects.map { it.identifier.name.value }

    @Test
    fun the_store_defines_every_object_a_marten_10_event_store_creates() {
        val objects = store().storage.allObjects()
        assertEquals(
            listOf(
                "mt_doc_deadletterevent", "mt_event_progression", "mt_event_projection_floors", "mt_event_range_marks", "mt_events",
                "mt_high_water_late_events", "mt_high_water_skips", "mt_parked_identities", "mt_rebuild_plan", "mt_rebuild_queue", "mt_streams",
            ),
            names(objects.filterIsInstance<Table>()).sorted(),
        )
        assertEquals(listOf("mt_events_sequence"), names(objects.filterIsInstance<Sequence>()))
        val functions = names(objects.filterIsInstance<Function>())
        assertEquals(26, functions.size, "$functions")
        assertTrue(functions.containsAll(listOf("mt_quick_append_events", "mt_archive_stream", "mt_unarchive_stream", "mt_mark_event_progression", "mt_mark_progression_with_skip")), "$functions")
        assertEquals(functions.size, functions.toSet().size, "no function twice")
    }

    @Test
    fun guid_streams_in_one_tenant_are_keyed_by_a_uuid() {
        val store = store()
        val streams = store.table("mt_streams")
        assertEquals(listOf("id"), streams.primaryKeyColumns)
        assertEquals("uuid", streams.columnFor("id")!!.type)
        assertNotNull(streams.columnFor("tenant_id"), "tenant_id is always there, holding *DEFAULT* in one tenant")

        val events = store.table("mt_events")
        assertEquals(listOf("seq_id"), events.primaryKeyColumns)
        assertEquals("uuid", events.columnFor("stream_id")!!.type)
        assertEquals(listOf("stream_id", "version"), indexColumns(events, "pk_mt_events_stream_and_version"))
        assertEquals(listOf("stream_id"), events.foreignKeys.single().columnNames.toList())
        assertEquals("fkey_mt_events_stream_id", events.foreignKeys.single().name.value)
    }

    @Test
    fun string_streams_are_keyed_by_a_varchar() {
        val store = store { it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) } }
        assertEquals("varchar", store.table("mt_streams").columnFor("id")!!.type)
        assertEquals("varchar", store.table("mt_events").columnFor("stream_id")!!.type)
        assertTrue(QuickAppendSignature.expected(store.options.events).arguments.startsWith("stream character varying, "))
    }

    @Test
    fun conjoined_tenancy_puts_the_tenant_first_in_the_stream_key_and_in_the_events_reference() {
        val store = store { it.events { e -> e.tenancyStyle(TenancyStyle.CONJOINED) } }
        assertEquals(listOf("tenant_id", "id"), store.table("mt_streams").primaryKeyColumns)

        val events = store.table("mt_events")
        assertEquals(listOf("tenant_id", "stream_id", "version"), indexColumns(events, "pk_mt_events_stream_and_version"))
        val reference = events.foreignKeys.single()
        assertEquals("fkey_mt_events_stream_id_tenant_id", reference.name.value)
        assertEquals(listOf("tenant_id", "stream_id"), reference.columnNames.toList())
        assertEquals(listOf("tenant_id", "id"), reference.linkedNames.toList())
    }

    @Test
    fun the_metadata_columns_are_always_on_mt_events_and_only_the_enabled_ones_are_parameters_of_the_append() {
        val plain = store()
        for (column in listOf("correlation_id", "causation_id", "headers", "user_name", "is_skipped", "is_archived")) {
            assertNotNull(plain.table("mt_events").columnFor(column), "$column, as Marten 10 creates the table whatever the metadata settings")
        }
        assertEquals(
            "stream uuid, stream_type character varying, tenantid character varying, event_ids uuid[], event_types character varying[], " +
                "dotnet_types character varying[], bodies jsonb[], bdatas bytea[], timestamps timestamp with time zone[], expected_version bigint",
            QuickAppendSignature.expected(plain.options.events).arguments,
        )

        val all = store { it.events { e -> e.enableAllMetadata() } }
        assertEquals(
            "stream uuid, stream_type character varying, tenantid character varying, event_ids uuid[], event_types character varying[], " +
                "dotnet_types character varying[], bodies jsonb[], bdatas bytea[], causation_ids character varying[], correlation_ids character varying[], " +
                "headers jsonb[], user_names character varying[], timestamps timestamp with time zone[], expected_version bigint",
            QuickAppendSignature.expected(all.options.events).arguments,
        )

        val headersOnly = store { it.events { e -> e.headersEnabled(true) } }
        val script = headersOnly.storage.toDatabaseScript()
        val append = script.substring(script.indexOf("mt_quick_append_events"))
        assertTrue(append.contains("headers jsonb[]"), "the append takes the headers")
        assertFalse(append.substringBefore("LANGUAGE").contains("causation_ids"), "and not the metadata that is off")
    }

    @Test
    fun the_optional_indexes_on_mt_events_are_off_unless_asked_for() {
        assertNull(store().table("mt_events").indexFor("idx_mt_events_event_id"))
        assertNull(store().table("mt_events").indexFor("idx_mt_events_event_type_seq_id"))

        val indexed = store { it.events { e -> e.enableUniqueIndexOnEventId(true).enableEventTypeIndex(true) } }.table("mt_events")
        assertEquals(listOf("id"), indexColumns(indexed, "idx_mt_events_event_id"))
        assertEquals(listOf("type", "seq_id"), indexColumns(indexed, "idx_mt_events_event_type_seq_id"))
    }

    @Test
    fun the_events_can_live_in_a_schema_of_their_own() {
        val store = store { it.databaseSchemaName("sales").events { e -> e.databaseSchemaName("sales_events") } }
        assertEquals(listOf("sales", "sales_events"), store.storage.allSchemaNames().sorted())

        val objects = store.storage.allObjects()
        fun schemaOf(name: String) = objects.first { it.identifier.name.value == name }.identifier.schema.value
        assertEquals("sales_events", schemaOf("mt_events"))
        assertEquals("sales_events", schemaOf("mt_streams"))
        assertEquals("sales_events", schemaOf("mt_events_sequence"))
        assertEquals("sales_events", schemaOf("mt_quick_append_events"))
        assertEquals("sales_events", schemaOf("mt_doc_deadletterevent"), "Marten keeps the dead letter events with the events")
        assertEquals("sales", schemaOf("mt_immutable_timestamp"), "the system functions stay in the store's schema")

        val script = store.storage.toDatabaseScript()
        assertTrue(script.contains("sales_events.mt_events"), "every name in the DDL is qualified with its schema")
        assertFalse(script.contains("public.mt_"), "none of the store's objects lands in public")
    }

    @Test
    fun the_creation_script_needs_no_database() {
        // NoDatabase throws on any connection: an export for Flyway or Liquibase runs in a build, with no server
        val script = store().storage.toDatabaseScript()
        for (name in listOf("mt_streams", "mt_events", "mt_event_progression", "mt_events_sequence", "mt_quick_append_events")) {
            assertTrue(script.contains("public.$name"), name)
        }
        assertTrue(script.indexOf("public.mt_streams") < script.indexOf("public.mt_events "), "mt_streams is created before the table that references it")
    }

    @Test
    fun the_scripts_can_be_written_to_a_file_or_by_feature_without_a_database(@TempDir directory: Path) {
        val store = store { it.databaseSchemaName("sales") }
        val file = directory.resolve("one/creation.sql")
        Files.createDirectories(file.parent)
        store.storage.writeCreationScriptToFile(file)
        assertTrue(Files.readString(file).contains("sales.mt_events"))

        val byType = directory.resolve("by-type")
        store.storage.writeScriptsByType(byType)
        val written = Files.list(byType).use { paths -> paths.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(listOf("all.sql", "deadletterevent.sql", "eventstore.sql", "schemas.sql", "system_functions.sql"), written)
        val all = Files.readAllLines(byType.resolve("all.sql")).filter { it.isNotBlank() }
        assertTrue(all.indexOfFirst { it.contains("schemas.sql") } < all.indexOfFirst { it.contains("eventstore.sql") }, "$all")
        assertTrue(all.indexOfFirst { it.contains("deadletterevent.sql") } < all.indexOfFirst { it.contains("eventstore.sql") }, "the event store depends on the dead letter events: $all")
        assertTrue(Files.readString(byType.resolve("eventstore.sql")).contains("mt_quick_append_events"))
    }

    // ---------------------------------------------------------------- Marten's adding_custom_schema_objects

    @Test
    fun extension_feature_is_not_active_without_any_extended_objects() {
        assertFalse(store().storage.database.buildFeatureSchemas().any { it.identifier == "Extended" })
    }

    @Test
    fun extension_feature_is_active_with_custom_extended_objects() {
        val table = Table(DbObjectName(Identifier.of("public"), Identifier.of("names")))
        table.addColumn("name", "varchar").asPrimaryKey()
        val store = store { it.addSchemaObject(table) }

        assertTrue(store.storage.database.buildFeatureSchemas().any { it.identifier == "Extended" })
        assertTrue(store.storage.allObjects().contains(table))
        assertEquals(listOf<SchemaObject>(table), store.options.extendedSchemaObjects)
        assertTrue(store.storage.toDatabaseScript().contains("public.names"))
    }

    @Test
    fun every_identifier_in_the_exported_ddl_came_through_the_quoting_types() {
        // A schema name with characters that need quoting is quoted wherever it is written, function bodies included
        val script = store { it.databaseSchemaName("select") }.storage.toDatabaseScript()
        assertTrue(script.contains("\"select\".mt_events"), "a keyword schema name is quoted as quote_ident would")
        assertFalse(Regex("[^\"]select\\.mt_").containsMatchIn(script), "and never written bare")
    }
}
