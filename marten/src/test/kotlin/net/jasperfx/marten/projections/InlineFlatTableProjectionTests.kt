package net.jasperfx.marten.projections

import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.events.ConfiguresFlatTable
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.projections.InvalidProjectionException
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.flattened.FlatTableProjection
import net.jasperfx.projections.flattened.SchemaNameSource
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID

/** The rows of a flat table, read past the store. */
object FlatRows {
    fun all(schema: String, table: String): List<Map<String, Any?>> = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select * from ").appendIdentifier(DbObjectName(Identifier.of(schema), Identifier.of(table))).toString()
        conn.createStatement().use { statement ->
            statement.executeQuery(sql).use { rs ->
                buildList {
                    while (rs.next()) add((1..rs.metaData.columnCount).associate { rs.metaData.getColumnName(it) to rs.getObject(it) })
                }
            }
        }
    }

    fun execute(sql: SqlText) = TestDataSource().connection.use { conn -> conn.createStatement().use { it.execute(sql.toString()) } }
}

// ---- Marten's Flattened/Values*.cs and WriteTableWith…Projection.cs ----

class ValuesSet(
    val a: Int = 0, val b: Int = 0, val c: Int = 0, val d: Int = 0,
    val name: String? = null, val guid: UUID = UUID(0L, 0L), val time: OffsetDateTime? = null,
)
class ValuesAdded(val a: Int = 0, val b: Int = 0, val c: Int = 0, val d: Int = 0, val name: String? = null)
class ValuesSubtracted(val a: Int = 0, val b: Int = 0, val c: Int = 0, val d: Int = 0, val name: String? = null)
class ValuesDeleted(val name: String? = null)

private val LETTERS = listOf("a", "b", "c", "d")

/** Marten's `WriteTableWithGuidIdentifierProjection` and `WriteTableWithStringIdentifierProjection`. */
class WriteTableByStreamProjection(table: String, key: Class<*>) : FlatTableProjection(table, SchemaNameSource.DOCUMENT_SCHEMA) {
    init {
        table().addColumn("id", key).asPrimaryKey()
        project(ValuesSet::class.java) { map ->
            LETTERS.forEach { map.map(it) }
            map.setValue("status", "new")
            map.setValue("revision", 1)
        }
        project(ValuesAdded::class.java) { map ->
            LETTERS.forEach { map.incrementBy(it) }
            map.increment("revision")
            map.setValue("status", "old")
        }
        project(ValuesSubtracted::class.java) { map ->
            LETTERS.forEach { map.decrementBy(it) }
            map.decrement("revision")
            map.setValue("status", "old")
        }
        delete(ValuesDeleted::class.java)
    }
}

/** Marten's `WriteTableWithEventMemberIdentityProjection`. */
class WriteTableWithEventMemberIdentityProjection : FlatTableProjection("member_values", SchemaNameSource.DOCUMENT_SCHEMA) {
    init {
        table().addColumn("name", String::class.java).asPrimaryKey()
        project(ValuesSet::class.java, { map ->
            LETTERS.forEach { map.map(it) }
            map.setValue("status", "new")
            map.setValue("revision", 1)
            map.map("guid")
            map.map("time")
        }, "name")
        project(ValuesAdded::class.java, { map ->
            LETTERS.forEach { map.incrementBy(it) }
            map.increment("revision")
            map.setValue("status", "old")
        }, "name")
        project(ValuesSubtracted::class.java, { map ->
            LETTERS.forEach { map.decrementBy(it) }
            map.decrement("revision")
            map.setValue("status", "old")
        }, "name")
        delete(ValuesDeleted::class.java, "name")
    }
}

// ---- Marten's SiteProjection ----

class SiteCreated(val name: String = "")
class SiteEnrolledToLite
class SiteLocationRecorded(val latitude: BigDecimal = BigDecimal.ZERO, val longitude: BigDecimal = BigDecimal.ZERO)

class SiteProjection : FlatTableProjection("site_projection", SchemaNameSource.DOCUMENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        options().teardownDataOnRebuild(true)
        project(SiteCreated::class.java) { map ->
            map.map("name")
            map.setValue("is_lite", 0)
            map.setValue("created_at", Instant.now().toString())
        }
        project(SiteEnrolledToLite::class.java) { map -> map.setValue("is_lite", 0) }
        project(SiteLocationRecorded::class.java) { map -> map.map("latitude"); map.map("longitude") }
    }
}

/** What the end-to-end classes of Marten's `Flattened` folder share. */
abstract class FlatTableContext(schemaName: String) : OneOffConfigurationsContext(schemaName) {
    protected fun row(table: String, column: String, value: Any): Map<String, Any?>? =
        FlatRows.all(schemaName, table).filter { it[column] == value }.also { assertTrue(it.size <= 1) }.singleOrNull()

    protected fun existing(table: String): Table =
        TestDataSource().connection.use { Table(DbObjectName(Identifier.of(schemaName), Identifier.of(table))).fetchExisting(it) }!!

    protected fun save(vararg events: Pair<Any, Any>) = session.let { session ->
        for ((stream, event) in events) if (stream is UUID) session.events.append(stream, event) else session.events.append(stream as String, event) // sql-gate: events appended to a stream, not SQL
        session.saveChanges()
    }

    protected fun Map<String, Any?>?.shouldHave(a: Int, b: Int, c: Int, d: Int) {
        assertNotNull(this)
        assertEquals(listOf(a, b, c, d), LETTERS.map { this!![it] })
    }
}

/** Marten's `flat_table_projection_with_stream_id_identifier_end_to_end.cs`. */
class FlatTableProjectionWithStreamIdIdentifierTests : FlatTableContext("projections_flat_stream_id") {
    private fun build(): DocumentStore = storeOptions { options ->
        options.projections { it.add(WriteTableByStreamProjection("values", UUID::class.java), ProjectionLifecycle.INLINE) }
    }

    @Test
    fun table_should_be_built() {
        build().storage.applyAllConfiguredChangesToDatabase()
        val table = existing("values")
        assertEquals(listOf("id"), table.primaryKeyColumns)
        assertEquals(listOf("a", "b", "c", "d", "id", "revision", "status"), table.columns.map { it.name }.sorted())
    }

    @Test
    fun functions_are_built() {
        val store = build()
        store.storage.applyAllConfiguredChangesToDatabase()
        val functions = TestDataSource().connection.use { conn ->
            conn.prepareStatement("select p.proname from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = ?").use { ps ->
                ps.setString(1, schemaName)
                ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
            }
        }
        for (event in listOf("valuesadded", "valuesset", "valuessubtracted")) {
            assertTrue("mt_upsert_values_$event" in functions, "$event in $functions")
        }
    }

    @Test
    fun try_compilation() {
        storeOptions { options -> options.projections { it.add(SiteProjection(), ProjectionLifecycle.INLINE) } }
        val id = UUID.randomUUID()
        save(id to SiteCreated("one"))
        // the event maps some of the table's columns, so it only updates (marten#4255)
        assertNull(row("site_projection", "id", id))
    }

    @Test
    fun the_schema_is_the_same_the_second_time() {
        val store = build()
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
        separateStore { options ->
            options.projections { it.add(WriteTableByStreamProjection("values", UUID::class.java), ProjectionLifecycle.INLINE) }
        }.storage.assertDatabaseMatchesConfiguration()
    }

    /** What an operator sees of a store that has a flat table beside another one: the second is written, the first is as it was. */
    @Test
    fun a_projection_shared_by_two_stores_writes_to_the_table_of_each() {
        val other = "projections_flat_second"
        val projection = WriteTableByStreamProjection("values", UUID::class.java)
        val first = storeOptions { options -> options.projections { it.add(projection, ProjectionLifecycle.INLINE) } }
        TestSchemas.drop(TestDataSource(), other)
        try {
            StoreOptions.builder(TestDataSource()).databaseSchemaName(other).autoCreate(AutoCreate.ALL)
                .projections { it.add(projection, ProjectionLifecycle.INLINE) }.buildStore().use { second ->
                    val id = UUID.randomUUID()
                    for ((store, a) in listOf(first to 1, second to 2)) store.lightweightSession().use {
                        it.events.startStream(id, ValuesSet(a = a))
                        it.saveChanges()
                    }
                    assertEquals(1, row("values", "id", id)!!["a"])
                    assertEquals(2, FlatRows.all(other, "values").single()["a"])
                }
        } finally {
            TestSchemas.drop(TestDataSource(), other)
        }
    }
}

/** Marten's `flat_table_projection_with_stream_key_identifier_end_to_end.cs`. */
class FlatTableProjectionWithStreamKeyIdentifierTests : FlatTableContext("projections_flat_stream_key") {
    private val built: DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        options.projections { it.add(WriteTableByStreamProjection("string_values", String::class.java), ProjectionLifecycle.INLINE) }
    }
    private val stream = UUID.randomUUID().toString()

    @Test
    fun table_should_be_built() {
        built.storage.applyAllConfiguredChangesToDatabase()
        val table = existing("string_values")
        assertEquals(listOf("id"), table.primaryKeyColumns)
        assertEquals(listOf("a", "b", "c", "d", "id", "revision", "status"), table.columns.map { it.name }.sorted())
    }

    @Test
    fun set_values_on_new_row() {
        save(stream to ValuesSet(3, 4, 5, 6))
        val data = row("string_values", "id", stream)
        data.shouldHave(3, 4, 5, 6)
        assertEquals("new" to 1, data!!["status"] to data["revision"])
    }

    @Test
    fun set_values_on_existing_row() {
        save(stream to ValuesSet(1, 2, 3, 4))
        save(stream to ValuesSet(3, 4, 5, 6))
        val data = row("string_values", "id", stream)
        data.shouldHave(3, 4, 5, 6)
        assertEquals("new" to 1, data!!["status"] to data["revision"])
    }

    @Test
    fun increment_values_on_existing_row() {
        save(stream to ValuesSet(1, 2, 3, 4))
        save(stream to ValuesAdded(3, 4, 5, 6))
        val data = row("string_values", "id", stream)
        data.shouldHave(4, 6, 8, 10)
        assertEquals("old" to 2, data!!["status"] to data["revision"])
    }

    @Test
    fun decrement_values_on_existing_row() {
        save(stream to ValuesSet(10, 10, 10, 10))
        save(stream to ValuesSubtracted(3, 4, 5, 6))
        row("string_values", "id", stream).shouldHave(7, 6, 5, 4)
    }

    @Test
    fun delete_a_row() {
        save(stream to ValuesSet(10, 10, 10, 10))
        save(stream to ValuesDeleted())
        assertNull(row("string_values", "id", stream))
    }

    /** Not Marten's: a stream key is a stored value nobody checked, and it is only ever a parameter. */
    @Test
    fun a_stream_key_is_a_value_and_never_sql() {
        for (key in listOf("it's", "'; drop table string_values; --", "\\' or 1=1", "a\"b", "?", "\$1", ":id")) {
            save(key to ValuesSet(1, 2, 3, 4))
            row("string_values", "id", key).shouldHave(1, 2, 3, 4)
            save(key to ValuesDeleted())
            assertNull(row("string_values", "id", key))
        }
    }
}

/** Marten's `flat_table_projection_with_event_member_identifier_end_to_end.cs`. */
class FlatTableProjectionWithEventMemberIdentifierTests : FlatTableContext("projections_flat_member") {
    private val built: DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        options.projections { it.add(WriteTableWithEventMemberIdentityProjection(), ProjectionLifecycle.INLINE) }
    }
    private val stream = UUID.randomUUID().toString()

    @Test
    fun table_should_be_built() {
        built.storage.applyAllConfiguredChangesToDatabase()
        val table = existing("member_values")
        assertEquals(listOf("name"), table.primaryKeyColumns)
        assertEquals(listOf("a", "b", "c", "d", "guid", "name", "revision", "status", "time"), table.columns.map { it.name }.sorted())
    }

    @Test
    fun set_values_on_new_row() {
        save(stream to ValuesSet(3, 4, 5, 6, name = "red"))
        val data = row("member_values", "name", "red")
        data.shouldHave(3, 4, 5, 6)
        assertEquals("new" to 1, data!!["status"] to data["revision"])
    }

    @Test
    fun set_values_on_existing_row() {
        val guid = UUID.randomUUID()
        val now = OffsetDateTime.now(ZoneOffset.ofHours(2))
        save(stream to ValuesSet(1, 2, 3, 4, "blue", guid, now))
        save(stream to ValuesSet(3, 4, 5, 6, "blue", guid, now))
        val data = row("member_values", "name", "blue")
        data.shouldHave(3, 4, 5, 6)
        assertEquals("new" to 1, data!!["status"] to data["revision"])
        assertEquals(guid, data["guid"])
        // the column holds the instant, cut to microseconds as Npgsql cuts it
        assertEquals(now.toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS), (data["time"] as java.sql.Timestamp).toInstant())
    }

    @Test
    fun increment_values_on_existing_row() {
        save(stream to ValuesSet(1, 2, 3, 4, "green"))
        save(stream to ValuesAdded(3, 4, 5, 6, "green"))
        val data = row("member_values", "name", "green")
        data.shouldHave(4, 6, 8, 10)
        assertEquals("old" to 2, data!!["status"] to data["revision"])
    }

    @Test
    fun decrement_values_on_existing_row() {
        save(stream to ValuesSet(10, 10, 10, 10, "orange"))
        save("orange" to ValuesSubtracted(3, 4, 5, 6, "orange"))
        row("member_values", "name", "orange").shouldHave(7, 6, 5, 4)
    }

    @Test
    fun delete_a_row() {
        save(stream to ValuesSet(10, 10, 10, 10, "purple", UUID.randomUUID(), OffsetDateTime.now()))
        save(stream to ValuesDeleted("purple"))
        assertNull(row("member_values", "name", "purple"))
    }
}

// ---- Marten's Bug_3643 ----

data class MyStruct(val primitiveValue: String = "")
data class MyClass(val primitiveValue: String = "")
class MyEvent(val id: UUID = UUID(0L, 0L), val myStruct: MyStruct = MyStruct(), val myClass: MyClass? = null)

class MyTableProjection : FlatTableProjection("my_table_projection", SchemaNameSource.EVENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        options().teardownDataOnRebuild(true)
        project(MyEvent::class.java) { map -> map.map("myStruct.primitiveValue"); map.map("myClass.primitiveValue") }
    }
}

// ---- Marten's Bug_4255 ----

class Bug4255EventA(val id: UUID = UUID(0L, 0L), val otherId: UUID = UUID(0L, 0L), val field: String = "")
class Bug4255EventB(val field: String = "")

class Bug4255Projection : FlatTableProjection("bug_4255_proj", SchemaNameSource.DOCUMENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        table().addColumn("other_id", UUID::class.java)
        table().addColumn("field", String::class.java)
        project(Bug4255EventA::class.java, { map -> map.map("otherId", "other_id"); map.map("field", "field") }, "id")
        project(Bug4255EventB::class.java) { map -> map.map("field", "field") }
    }
}

// ---- Marten's Bug_4290_4291 ----

enum class Bug4290Status { Active, Suspended, Closed }
class Bug4290StatusChanged(val status: Bug4290Status = Bug4290Status.Active, val previousStatus: Bug4290Status? = null)

/** Marten's `Bug4290LegacyId`: a type around one value. Nothing registers it, as nothing registers a document's wrapped id. */
data class Bug4290LegacyId(val value: Int = 0)
class Bug4290LegacyAssigned(val primaryId: Bug4290LegacyId = Bug4290LegacyId(), val secondaryId: Bug4290LegacyId? = null)

/** The columns are the store's for an enum: `varchar` or `integer`, as it holds a duplicated enum. */
class Bug4290StatusProjection : FlatTableProjection("bug_4290_status", SchemaNameSource.EVENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(Bug4290StatusChanged::class.java) { map -> map.map("status"); map.map("previousStatus") }
    }
}

class Bug4290LegacyProjection : FlatTableProjection("bug_4290_legacy", SchemaNameSource.EVENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(Bug4290LegacyAssigned::class.java) { map -> map.map("primaryId"); map.map("secondaryId") }
    }
}

// ---- Marten's CoreTests Bug_4224 and culture_invariant_ddl_identifiers ----

class TestEvent(val fakeId: UUID = UUID(0L, 0L), val year: Int = 0, val month: Int = 0)

class TestProjector : FlatTableProjection("bug_4224", "TestRecords"), ConfiguresFlatTable {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        table().addColumn("fake_id", UUID::class.java)
        table().addColumn("year", Int::class.javaObjectType)
        table().addColumn("month", Int::class.javaObjectType)
        project(TestEvent::class.java) { map -> map.map("fakeId", "fake_id"); map.map("year", "year"); map.incrementBy("month", "month") }
    }

    override fun configureTable(table: Table) {
        table.addIndex("ix_test_records_unique", "fake_id", "year", "month").isUnique = true
    }
}

class FlatImportStarted(val started: OffsetDateTime, val activityType: String, val customerId: String, val plannedSteps: Int)
class FlatImportProgress(val stepName: String, val records: Int, val invalids: Int)
class FlatImportFinished(val finished: OffsetDateTime)
class FlatImportFailed

/** Marten's `FlatImportProjection`. */
class FlatImportProjection : FlatTableProjection("import_history", SchemaNameSource.EVENT_SCHEMA), ConfiguresFlatTable {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(FlatImportStarted::class.java) { map ->
            map.map("activityType", "activity_type").notNull()
            map.map("customerId", "customer_id")
            map.map("plannedSteps", "total_steps")
            map.map("started")
            map.setValue("status", "started")
            map.setValue("step_number", 0)
            map.setValue("records", 0)
        }
        project(FlatImportProgress::class.java) { map ->
            map.increment("step_number")
            map.incrementBy("records")
            map.setValue("status", "working")
        }
        project(FlatImportFinished::class.java) { map ->
            map.map("finished")
            map.setValue("status", "completed")
        }
        delete(FlatImportFailed::class.java)
    }

    override fun configureTable(table: Table) { table.modifyColumn("total_steps").defaultValue(0) }
}

class InvoiceIssued(val amount: BigDecimal = BigDecimal.ZERO)

class InvoiceFlatTableProjection : FlatTableProjection("Invoices", SchemaNameSource.EVENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(InvoiceIssued::class.java) { map -> map.map("amount") }
    }
}

// ---- the JVM's own ----

class EveryKind(
    val flag: Boolean = false, val small: Short = 0, val big: Long = 0, val single: Float = 0f, val twice: Double = 0.0, val money: BigDecimal? = null,
    val moment: Instant? = null, val offset: OffsetDateTime? = null, val day: LocalDate? = null, val time: LocalTime? = null, val span: Duration? = null,
    val tags: List<String>? = null, val numbers: IntArray? = null,
)

class EveryKindProjection : FlatTableProjection("every_kind", SchemaNameSource.DOCUMENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(EveryKind::class.java) { map ->
            for (m in listOf("flag", "small", "big", "single", "twice", "money", "moment", "offset", "day", "time", "span", "tags", "numbers")) map.map(m)
        }
    }
}

class StatusProjection(private val text: String) : FlatTableProjection("quoted_status", SchemaNameSource.DOCUMENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(SiteCreated::class.java) { map -> map.setValue("status", text) }
    }
}

/** A column whose name PostgreSQL reserves, one the table alone has, and a value a function reads. */
class ReservedNames : FlatTableProjection("order", SchemaNameSource.DOCUMENT_SCHEMA), ConfiguresFlatTable {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(ValuesSet::class.java) { map ->
            map.map("user", String::class.java) { it.name }
            map.incrementBy("limit", Int::class.javaObjectType) { it.a }
        }
        project(ValuesAdded::class.java) { map -> map.incrementBy("limit", Int::class.javaObjectType) { it.a } }
    }

    override fun configureTable(table: Table) {
        table.modifyColumn("user").notNull()
    }
}

/** A column only the table has makes every event type a partial mapping, as in Marten. */
class ExtraColumn : FlatTableProjection("extra_column", SchemaNameSource.DOCUMENT_SCHEMA), ConfiguresFlatTable {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(SiteCreated::class.java) { map -> map.map("name") }
    }

    override fun configureTable(table: Table) { table.addColumn("noted_by_hand", "text") }
}

/** Two classes named `Date`, in two packages; a nested class would carry its outer class's name into the function's. */
class SameSimpleNames : FlatTableProjection("same_names", SchemaNameSource.DOCUMENT_SCHEMA) {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(java.util.Date::class.java) { map -> map.setValue("came", "first") }
        project(java.sql.Date::class.java) { map -> map.setValue("came", "second") }
    }
}

class SecondKey : FlatTableProjection("second_key", SchemaNameSource.DOCUMENT_SCHEMA), ConfiguresFlatTable {
    init {
        table().addColumn("id", UUID::class.java).asPrimaryKey()
        project(SiteCreated::class.java) { map -> map.map("name") }
    }

    override fun configureTable(table: Table) { table.addColumn("name_too", "varchar").asPrimaryKey() }
}

/** Marten's `flat_table_projection_regressions`, its two `CoreTests` for a flat table, and the JVM's own. */
class FlatTableProjectionRegressionTests : FlatTableContext("projections_flat_regressions") {
    private val stream = UUID.randomUUID()

    private fun store(projection: FlatTableProjection, enums: EnumStorage? = null): DocumentStore = storeOptions { options ->
        if (enums != null) options.duplicatedFieldEnumStorage(enums)
        options.projections { it.add(projection, ProjectionLifecycle.INLINE) }
    }

    // Marten: Bug_3643_using_struct_in_map_flattableprojection
    @Test
    fun add_event_that_requires_mapping_a_struct_and_a_class() {
        store(MyTableProjection())
        save(stream to MyEvent(UUID.randomUUID(), MyStruct("StructValue"), null))
        val row = row("my_table_projection", "id", stream)!!
        assertEquals("StructValue", row["my_struct_primitive_value"])
        assertNull(row["my_class_primitive_value"])
    }

    // ---- Marten: Bug_4255_flat_table_not_null_constraint

    private fun bug4255() {
        store(Bug4255Projection()).storage.applyAllConfiguredChangesToDatabase()
        // the column made stricter out of band, as in Marten's test
        FlatRows.execute(SqlText().append("alter table ").appendIdentifier(DbObjectName(Identifier.of(schemaName), Identifier.of("bug_4255_proj")))
            .append(" alter column other_id set not null"))
    }

    @Test
    fun partial_event_on_existing_row_updates_without_violating_not_null() {
        bug4255()
        val other = UUID.randomUUID()
        save(stream to Bug4255EventA(stream, other, "initial"))
        save(stream to Bug4255EventB("changed"))
        val row = row("bug_4255_proj", "id", stream)!!
        assertEquals(other to "changed", row["other_id"] to row["field"])
    }

    @Test
    fun partial_event_on_new_stream_is_a_safe_noop() {
        bug4255()
        save(stream to Bug4255EventB("first-is-b"))
        assertNull(row("bug_4255_proj", "id", stream))
    }

    @Test
    fun full_mapping_event_still_uses_insert_on_conflict() {
        bug4255()
        val other = UUID.randomUUID()
        save(stream to Bug4255EventA(stream, other, "hello"))
        val row = row("bug_4255_proj", "id", stream)!!
        assertEquals(other to "hello", row["other_id"] to row["field"])
    }

    // ---- Marten: Bug_4290_4291_flat_table_enum_and_value_types

    @Test
    fun enum_stored_as_string_when_DuplicatedFieldEnumStorage_is_AsString() {
        store(Bug4290StatusProjection(), EnumStorage.AS_STRING)
        save(stream to Bug4290StatusChanged(Bug4290Status.Active))
        assertEquals("Active", row("bug_4290_status", "id", stream)!!["status"])
    }

    @Test
    fun enum_stored_as_int_when_DuplicatedFieldEnumStorage_is_AsInteger() {
        store(Bug4290StatusProjection(), EnumStorage.AS_INTEGER)
        save(stream to Bug4290StatusChanged(Bug4290Status.Suspended))
        assertEquals(1, row("bug_4290_status", "id", stream)!!["status"])
    }

    @Test
    fun nullable_enum_stored_as_string_with_value_present() {
        store(Bug4290StatusProjection(), EnumStorage.AS_STRING)
        save(stream to Bug4290StatusChanged(Bug4290Status.Active, Bug4290Status.Suspended))
        assertEquals("Suspended", row("bug_4290_status", "id", stream)!!["previous_status"])
    }

    @Test
    fun nullable_enum_stored_as_dbnull_when_value_is_null() {
        store(Bug4290StatusProjection(), EnumStorage.AS_STRING)
        save(stream to Bug4290StatusChanged(Bug4290Status.Active, null))
        assertNull(row("bug_4290_status", "id", stream)!!["previous_status"])
    }

    @Test
    fun value_type_property_is_auto_unwrapped_to_inner_primitive() {
        store(Bug4290LegacyProjection())
        save(stream to Bug4290LegacyAssigned(Bug4290LegacyId(42)))
        assertEquals(42, row("bug_4290_legacy", "id", stream)!!["primary_id"])
    }

    @Test
    fun nullable_value_type_with_value_unwraps_to_inner_primitive() {
        store(Bug4290LegacyProjection())
        save(stream to Bug4290LegacyAssigned(Bug4290LegacyId(7), Bug4290LegacyId(99)))
        assertEquals(99, row("bug_4290_legacy", "id", stream)!!["secondary_id"])
    }

    @Test
    fun nullable_value_type_with_null_writes_dbnull() {
        store(Bug4290LegacyProjection())
        save(stream to Bug4290LegacyAssigned(Bug4290LegacyId(7), null))
        assertNull(row("bug_4290_legacy", "id", stream)!!["secondary_id"])
    }

    // Marten: CoreTests Bug_4224_unique_index_on_mixed_case_table. The save is the JVM's own: Marten's text for an
    // increment names the table unquoted, which PostgreSQL reads as another one (JasperFx/marten#6468)
    @Test
    fun should_not_fail_on_second_migration_with_unique_index() {
        TestSchemas.drop(TestDataSource(), "bug_4224")
        try {
            val store = store(TestProjector())
            store.storage.applyAllConfiguredChangesToDatabase()
            store.storage.applyAllConfiguredChangesToDatabase()
            store.storage.assertDatabaseMatchesConfiguration()

            save(stream to TestEvent(stream, 2026, 5))
            save(stream to TestEvent(stream, 2027, 5))
            assertEquals(listOf(2027 to 10), FlatRows.all("bug_4224", "TestRecords").map { it["year"] to it["month"] })
        } finally {
            TestSchemas.drop(TestDataSource(), "bug_4224")
        }
    }

    // Marten: CoreTests culture_invariant_ddl_identifiers
    @ParameterizedTest
    @ValueSource(strings = ["en-US", "tr-TR"])
    fun a_flat_table_upsert_function_name_is_the_same_whatever_the_current_culture(culture: String) {
        val original = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag(culture))
        try {
            val sql = store(InvoiceFlatTableProjection()).storage.toDatabaseScript()
            assertTrue("$schemaName.mt_upsert_invoices_invoiceissued(" in sql)
        } finally {
            Locale.setDefault(original)
        }
    }

    // Marten: Bug_2865_configuration_assertion_with_flat_table_projections, registered inline
    @Test
    fun should_be_able_to_assert_on_existence_of_flat_table_functions() {
        val store = store(FlatImportProjection())
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()

        save(stream to FlatImportStarted(OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1), "foo", "cust-1", 3))
        save(stream to FlatImportProgress("step-1", 3, 1))
        save(stream to FlatImportFinished(OffsetDateTime.now(ZoneOffset.UTC)))
        // no event type of this sample maps every column, so none makes a row (marten#4255). Marten's test asks for none
        assertNull(row("import_history", "id", stream))
    }

    // ---- the JVM's own

    @Test
    fun every_kind_of_value_goes_into_the_column_a_duplicated_field_would_have() {
        store(EveryKindProjection())
        val moment = Instant.parse("2026-12-26T10:11:12.123456789Z")
        save(stream to EveryKind(true, 7, 1L shl 40, 1.5f, 2.25, BigDecimal("12.340"), moment, moment.atOffset(ZoneOffset.ofHours(3)),
            LocalDate.of(2026, 12, 26), LocalTime.of(1, 2, 3), Duration.ofHours(30), listOf("a", "b'c"), intArrayOf(1, 2)))
        val types = existing("every_kind").columns.associate { it.name to it.type }
        assertEquals("timestamp without time zone", types["moment"])
        assertEquals("timestamp with time zone", types["offset"])
        assertEquals("jsonb", types["tags"])
        val row = row("every_kind", "id", stream)!!
        assertEquals(listOf(true, 7, 1L shl 40, 1.5f, 2.25, BigDecimal("12.340")), listOf("flag", "small", "big", "single", "twice", "money").map { row[it] })
        assertEquals("2026-12-26 10:11:12.123456", row["moment"].toString())
        assertEquals("[\"a\", \"b'c\"]", row["tags"].toString())
        assertEquals("{1,2}", row["numbers"].toString())

        val empty = UUID.randomUUID()
        save(empty to EveryKind())
        assertNull(row("every_kind", "id", empty)!!["moment"])
    }

    /** Marten 10.7.0 writes the text between quotes as it is (JasperFx/marten#6466). */
    @ParameterizedTest
    @ValueSource(strings = ["it's open", "'); drop table quoted_status; --", "back\\slash", "\$function\$", "", "a ? b"])
    fun a_text_set_by_a_projection_is_the_text_the_column_holds(text: String) {
        val store = store(StatusProjection(text))
        store.storage.applyAllConfiguredChangesToDatabase()
        save(stream to SiteCreated("one"))
        assertEquals(text, row("quoted_status", "id", stream)!!["status"])
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun names_postgresql_reserves_are_quoted() {
        store(ReservedNames()).storage.applyAllConfiguredChangesToDatabase()
        save(stream to ValuesSet(a = 3, name = "one"))
        save(stream to ValuesAdded(a = 4))
        val row = row("order", "id", stream)!!
        assertEquals("one" to 7, row["user"] to row["limit"])
    }

    @Test
    fun a_row_the_table_refuses_fails_the_save_and_leaves_no_event() {
        store(ReservedNames())
        assertThrows(CommandException::class.java) { save(stream to ValuesSet(a = 3, name = null)) }
        closeSession()
        assertNull(session.events.fetchStreamState(stream))
    }

    @Test
    fun a_column_only_the_table_has_makes_every_event_type_a_partial_mapping() {
        store(ExtraColumn())
        save(stream to SiteCreated("one"))
        assertEquals(emptyList<Any>(), FlatRows.all(schemaName, "extra_column"))
    }

    /** Marten 10.7.0 gives both one function and writes the first event with the second mapping (JasperFx/marten#6468, `FlatTableInteropTests`). */
    @Test
    fun two_event_types_of_one_simple_name_are_refused_when_the_store_is_built() {
        val refused = assertThrows(InvalidProjectionException::class.java) { store(SameSimpleNames()) }
        assertTrue(listOf("java.util.Date", "java.sql.Date", "mt_upsert_same_names_date").all { it in refused.message!! }, refused.message)
    }

    @Test
    fun a_table_with_two_keys_is_refused_when_the_store_is_built() {
        val refused = assertThrows(InvalidProjectionException::class.java) { store(SecondKey()) }
        assertTrue("single column primary key" in refused.message!!)
    }
}
