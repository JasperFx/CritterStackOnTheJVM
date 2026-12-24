package net.jasperfx.marten.documents

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.marten.BulkInsertMode
import net.jasperfx.marten.Casing
import net.jasperfx.marten.ComputedIndex
import net.jasperfx.marten.DocumentIndex
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.DuplicateField
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.SerializationOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.TenancyScope
import net.jasperfx.marten.UniqueIndex
import net.jasperfx.marten.UniqueIndexType
import net.jasperfx.marten.Version
import net.jasperfx.marten.patch
import net.jasperfx.marten.storage.DuplicatedField
import net.jasperfx.marten.storage.DuplicatedFields
import net.jasperfx.marten.storage.StoredMembers
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.IndexMethod
import net.jasperfx.weasel.tables.SortOrder
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.function.Consumer

private val EMPTY = UUID(0L, 0L)
private const val SCHEMA = "documents_duplicated_fields"

internal enum class DfColor { RED, GREEN, BLUE }

/** Marten's `Organization` of `duplicated_field.cs`. */
internal class Organization(
    var id: UUID = EMPTY,
    @DuplicateField var name: String? = null,
    @DuplicateField(indexMethod = IndexMethod.HASH, indexName = "idx_foo") var otherName: String? = null,
    @DuplicateField(indexSortOrder = SortOrder.DESC) var yetAnotherName: String? = null,
    @DuplicateField(pgType = "timestamp") var time: Instant = Instant.EPOCH,
    @DuplicateField var time2: Instant = Instant.EPOCH,
    var otherProp: String? = null,
)

internal class NullableDuplicateFieldTestDoc(
    var id: UUID = EMPTY,
    @DuplicateField var nullableDateTimeDuplicateFieldViaAttribute: Instant? = null,
    @DuplicateField var nullableIntDuplicateFieldViaAttribute: Int? = null,
    var nullableDuplicateField: Instant? = null,
)

internal class NonNullableDuplicateFieldTestDoc(
    var id: UUID = EMPTY,
    @DuplicateField(notNull = true) var nonNullableDuplicateFieldViaAttribute: Instant = Instant.EPOCH,
    var nonNullableDuplicateField: Instant = Instant.EPOCH,
)

/** Marten's `Application`, `ApplicationSubclass`, `Status` and `StatusType` (Bug_1931). */
internal enum class StatusType { UNKNOWN, STATUS_ONE, STATUS_TWO }
internal class Status(var date: Instant = Instant.EPOCH, var statusType: StatusType = StatusType.UNKNOWN)
internal open class Application(var id: Long = 0, var applicationNumber: String? = null, var status: Status? = null)
internal class ApplicationSubclass(var someOtherProperty: String? = null) : Application()

/** Marten's documents of `closed_shape_duplicated_fields_tests.cs`. */
internal class DfDoc(var id: UUID = EMPTY, var name: String = "")
internal class DfNullableDoc(var id: UUID = EMPTY, var optionalName: String? = null)
internal class DfEnumDoc(var id: UUID = EMPTY, var color: DfColor = DfColor.RED)
internal class DfReservedDoc(var id: UUID = EMPTY, var offset: Int = 0)

/** Marten's `Bug_5295` document: one member is stored under another name. */
internal class Bug5295Doc(
    var id: UUID = EMPTY,
    var status: String = "",
    @get:JsonProperty("st") @param:JsonProperty("st") var aliasedStatus: String = "",
    var job: JobState = JobState(),
    var copy: String = "",
    var statusCode: String = "",
)
internal class JobState(var progress: Int = 0)

/** Marten's documents of `Bug_1155_null_duplicate_fields.cs`. */
internal class NullableEnumDoc(var id: UUID = EMPTY, var color: DfColor? = null, var inner: NullableEnumInner? = null)
internal class NullableEnumInner(var color: DfColor = DfColor.RED, var number: Int = 0)

internal class FloatDoc(var id: UUID = EMPTY, var value: Float = 0f)
internal class VersionedObject(var id: String = "", var someIntData: Int = 0, @Version var version: UUID = EMPTY)
internal class HistoryDoc(var id: UUID = EMPTY, var urlHistory: Array<String>? = null)
internal class IntArrayDoc(var id: UUID = EMPTY, var numbers: IntArray? = null)
internal class TagListDoc(var id: UUID = EMPTY, var tags: MutableList<String>? = null)
internal class AnnotatedArrays(
    var id: UUID = EMPTY,
    @DuplicateField(pgType = "varchar[]") var array: Array<String>? = null,
    @DuplicateField(pgType = "varchar[]") var list: MutableList<String>? = null,
)
internal class NestedGuidParent(var id: UUID = EMPTY, var nested: NestedGuid? = null)
internal class NestedGuid(var someId: UUID = EMPTY)
internal class Bug1002(var id: String = "", var name: String? = null)
internal class Team(var id: UUID = EMPTY, @DuplicateField var name: String? = null)

/** Marten's `Bug_4916` and `Bug_5777` hierarchy: a member of a sub-class, and members nested in one. */
internal open class Smurf(var id: UUID = EMPTY, var ability: String? = null)
internal class PapaSmurf(var isVillageLeader: Boolean = false, var home: SmurfHome? = null) : Smurf()
internal class SmurfHome(var village: String? = null, var roof: SmurfRoof? = null)
internal class SmurfRoof(var colour: String? = null)

@JvmInline
internal value class CustomerNumber(val value: UUID)

/** A type that wraps a string, the JVM's twin of a .NET value type registered with the store. */
internal class DfSku @com.fasterxml.jackson.annotation.JsonCreator constructor(@get:com.fasterxml.jackson.annotation.JsonValue val code: String)

internal class DfInner(var name: String? = null, var size: Int = 0, var color: DfColor? = null, var date: Instant? = null, var deeper: DfDeeper? = null)
internal class DfDeeper(var code: String? = null)

/** One member of every kind a duplicated field can be. */
internal class DfKinds(
    var id: UUID = EMPTY,
    var string: String? = null,
    var letter: Char = 'a',
    var flag: Boolean = false,
    var tiny: Byte = 0,
    var small: Short = 0,
    var number: Int = 0,
    var large: Long = 0,
    var single: Float = 0f,
    var wide: Double = 0.0,
    var amount: BigDecimal? = null,
    var huge: BigInteger? = null,
    var guid: UUID? = null,
    var color: DfColor? = null,
    var moment: Instant? = null,
    var local: LocalDateTime? = null,
    var stamp: OffsetDateTime? = null,
    var day: LocalDate? = null,
    var clock: LocalTime? = null,
    var span: Duration? = null,
    var tags: Array<String>? = null,
    var counts: IntArray? = null,
    var ids: Array<UUID>? = null,
    var tagList: MutableList<String>? = null,
    var numberList: MutableList<Int>? = null,
    var colorList: MutableList<DfColor>? = null,
    var inner: DfInner? = null,
    var customer: CustomerNumber? = null,
    var sku: DfSku? = null,
    @Version var version: UUID = EMPTY,
)

@net.jasperfx.marten.MultiTenanted
internal class TenantedPerson(
    var id: UUID = EMPTY,
    @UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD, tenancyScope = TenancyScope.PER_TENANT) var email: String? = null,
)

internal class UniqueUserByColumns(
    var id: UUID = EMPTY,
    @UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD) var userName: String? = null,
    @UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD, indexName = "fullname") var firstName: String? = null,
    @UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD, indexName = "fullname") var surname: String? = null,
)

/**
 * Duplicated fields (#42, `docs/marten/INDEXES.md`): a member kept in a column of its own, filled by every write.
 *
 * The first parts are Marten's tests by name, each under a comment naming its file. Where Marten's test asserts
 * through a LINQ query on the member, the same rows are read by SQL on the column here: the query model is the
 * query nodes'. Marten's tests that are not ported are listed, with the reason, in the document.
 *
 * The rest is the JVM's own: every member kind through every write path, the SQL that fills a column against what
 * a write puts into it, the shapes that are refused, and the declarations.
 */
/** `Bug_237_duplicate_indexing_Tests`: Marten's `Issue` and `User`, cut to the member the test names. */
internal class Bug237User(var id: UUID = UUID.randomUUID())
internal class Bug237Issue(var id: UUID = UUID.randomUUID(), var assigneeId: UUID? = null)

class DocumentDuplicatedFieldTests : OneOffConfigurationsContext(SCHEMA) {
    private fun configured(type: Class<*>): Table {
        val name = store.mappingFor(type).tableName.qualifiedName
        return store.storage.allObjects().filterIsInstance<Table>().single { it.identifier.qualifiedName == name }
    }

    private fun existing(type: Class<*>): Table = TestDataSource().connection.use { configured(type).fetchExisting(it)!! }

    private fun ddl(type: Class<*>, index: String): String {
        val table = configured(type)
        assertTrue(table.hasIndex(index), "$index is not on ${table.identifier.qualifiedName}: ${table.indexes.map { it.name.value }}")
        return (table.indexFor(index) as IndexDefinition).toDDL(table)
    }

    private fun rows(sql: String, vararg values: Any?): List<String?> = TestDataSource().connection.use { c ->
        c.prepareStatement(sql).use { ps -> // sql-gate: SQL written in this test
            for ((i, value) in values.withIndex()) ps.setObject(i + 1, value)
            ps.executeQuery().use { rs ->
                val out = ArrayList<String?>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }
    }

    private fun execute(sql: String) = TestDataSource().connection.use { c -> c.createStatement().use { it.execute(sql) } } // sql-gate: SQL written in this test

    /** What the column [expression] reads holds for the document [id] of [type], as text. */
    private fun cell(type: Class<*>, expression: String, id: Any): String? {
        val table = store.mappingFor(type).tableName.qualifiedName
        return rows("select ($expression)::text from $table where id = ?", id).single() // sql-gate: SQL written in this test, from the test's own names
    }

    /** The type and the nullability of each column of [type]'s table, as the catalog has them, in the table's order. */
    private fun columns(type: Class<*>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        TestDataSource().connection.use { c ->
            c.prepareStatement(
                "select a.attname, format_type(a.atttypid, a.atttypmod) || case when a.attnotnull then ' not null' else '' end from pg_attribute a " +
                    "where a.attrelid = ?::regclass and a.attnum > 0 and not a.attisdropped order by a.attnum").use { ps ->
                ps.setString(1, store.mappingFor(type).tableName.qualifiedName)
                ps.executeQuery().use { rs -> while (rs.next()) out[rs.getString(1)] = rs.getString(2) }
            }
        }
        return out
    }

    /** The duplicated fields of [type] as a store with these settings resolves them, with no database. */
    private fun <T : Any> fields(
        type: Class<T>,
        schema: String = "public",
        serialization: Consumer<SerializationOptions.Builder> = Consumer { },
        duplicatedEnumStorage: EnumStorage? = null,
        withoutTimeZone: Boolean = true,
        configure: Consumer<DocumentMapping.Builder<T>> = Consumer { },
    ): List<DuplicatedField> {
        val builder = StoreOptions.builder(NoDatabase).databaseSchemaName(schema).serialization(serialization)
            .duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(withoutTimeZone).document(type, configure)
        if (duplicatedEnumStorage != null) builder.duplicatedFieldEnumStorage(duplicatedEnumStorage)
        val options = builder.build()
        val members = StoredMembers(StoreSerializer(options.serialization), schema, options.duplicatedFieldEnumStorage,
            options.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime)
        return DuplicatedFields.resolve(options.documentMappings.single(), members)
    }

    private fun <T : Any> field(type: Class<T>, path: String, pgType: String? = null, schema: String = "public",
                                serialization: Consumer<SerializationOptions.Builder> = Consumer { }, duplicatedEnumStorage: EnumStorage? = null): DuplicatedField =
        fields(type, schema, serialization, duplicatedEnumStorage) { m -> if (pgType == null) m.duplicate(path) else m.duplicate(path) { it.pgType(pgType) } }.single()

    private fun updateSql(store: net.jasperfx.marten.DocumentStore): String =
        SqlText().also { store.storage.createMigration().writeAllUpdates(it, PostgresqlMigrator(), AutoCreate.CREATE_OR_UPDATE) }.toString()

    // ============================================================ Marten: DocumentDbTests/Indexes/duplicated_field.cs

    /** Marten declares through `MappingFor(type).DuplicateField(name)`, which adds no index; `duplicate` here adds the one `Duplicate` adds. */
    @Test
    fun can_insert_document_with_duplicated_field_with_DuplicatedFieldEnumStorage_set_to_string() {
        storeOptions { it.duplicatedFieldEnumStorage(EnumStorage.AS_STRING).document(IndexTarget::class.java) { m -> m.duplicate("color") } }

        val document = targetsOf(1).single()
        document.color = IndexColor.RED
        session.insert(document)
        session.saveChanges()

        assertEquals(IndexColor.RED, store.querySession().use { it.load(IndexTarget::class.java, document.id) }!!.color)
        assertEquals("character varying", columns(IndexTarget::class.java)["color"])
        assertEquals("RED", cell(IndexTarget::class.java, "color", document.id), "the name, where the document holds the integer")
    }

    @Test
    fun can_insert_document_with_duplicated_field_with_not_null_constraint() {
        storeOptions {
            it.duplicatedFieldEnumStorage(EnumStorage.AS_STRING)
                .document(NonNullableDuplicateFieldTestDoc::class.java) { m -> m.duplicate("nonNullableDuplicateField") { o -> o.notNull() } }
        }
        val now = Instant.parse("2026-12-24T10:11:12.123456Z")
        val document = NonNullableDuplicateFieldTestDoc(UUID.randomUUID(), now, now)

        session.insert(document)
        session.saveChanges()

        val loaded = store.querySession().use { it.load(NonNullableDuplicateFieldTestDoc::class.java, document.id) }!!
        assertEquals(now, loaded.nonNullableDuplicateField)
        assertEquals(now, loaded.nonNullableDuplicateFieldViaAttribute)
        val columns = columns(NonNullableDuplicateFieldTestDoc::class.java)
        assertEquals("timestamp without time zone not null", columns["non_nullable_duplicate_field"])
        assertEquals("timestamp without time zone not null", columns["non_nullable_duplicate_field_via_attribute"])
        assertEquals("2026-12-24 10:11:12.123456", cell(NonNullableDuplicateFieldTestDoc::class.java, "non_nullable_duplicate_field", document.id))
    }

    @Test
    fun can_insert_document_with_duplicated_field_with_null_constraint() {
        storeOptions {
            it.duplicatedFieldEnumStorage(EnumStorage.AS_STRING)
                .document(NullableDuplicateFieldTestDoc::class.java) { m -> m.duplicate("nullableDuplicateField") { o -> o.notNull(false) } }
        }
        val document = NullableDuplicateFieldTestDoc(UUID.randomUUID())

        session.insert(document)
        session.saveChanges()

        val loaded = store.querySession().use { it.load(NullableDuplicateFieldTestDoc::class.java, document.id) }!!
        assertNull(loaded.nullableDuplicateField)
        assertNull(loaded.nullableDateTimeDuplicateFieldViaAttribute)
        assertNull(loaded.nullableIntDuplicateFieldViaAttribute)
        for (column in listOf("nullable_duplicate_field", "nullable_date_time_duplicate_field_via_attribute", "nullable_int_duplicate_field_via_attribute")) {
            assertNull(cell(NullableDuplicateFieldTestDoc::class.java, column, document.id), column)
        }
    }

    @Test
    fun can_bulk_insert_document_with_duplicated_field_with_null_constraint() {
        storeOptions {
            it.duplicatedFieldEnumStorage(EnumStorage.AS_STRING)
                .document(NullableDuplicateFieldTestDoc::class.java) { m -> m.duplicate("nullableDuplicateField") { o -> o.notNull(false) } }
        }
        val models = (1..10).map { NullableDuplicateFieldTestDoc(UUID.randomUUID(), nullableIntDuplicateFieldViaAttribute = if (it % 3 == 0) null else it) }

        store.bulkInsert(models, BulkInsertMode.OVERWRITE_EXISTING)

        for (model in models) {
            assertEquals(model.nullableIntDuplicateFieldViaAttribute?.toString(),
                cell(NullableDuplicateFieldTestDoc::class.java, "nullable_int_duplicate_field_via_attribute", model.id))
        }
    }

    @Test
    fun use_the_default_pg_type_for_the_member_type_if_not_overridden() {
        assertEquals("timestamp without time zone", fields(Organization::class.java).single { it.member.path == "time2" }.pgType)
    }

    @Test
    fun creates_btree_index_for_the_member() {
        storeOptions { it.registerDocumentType(Organization::class.java) }
        val index = configured(Organization::class.java).indexes.filterIsInstance<DocumentIndex>().single { it.columns.first() == "name" }
        assertEquals(IndexMethod.BTREE, index.method)
    }

    @Test
    fun can_override_index_type_and_name_on_the_attribute() {
        storeOptions { it.registerDocumentType(Organization::class.java) }
        val index = configured(Organization::class.java).indexFor("idx_foo") as DocumentIndex
        assertEquals(IndexMethod.HASH, index.method)
        assertEquals(listOf("other_name"), index.columns)
    }

    @Test
    fun can_override_index_sort_order_on_the_attribute() {
        storeOptions { it.registerDocumentType(Organization::class.java) }
        val index = configured(Organization::class.java).indexes.filterIsInstance<DocumentIndex>().single { it.columns.first() == "yet_another_name" }
        assertEquals(SortOrder.DESC, index.sortOrder)
        assertEquals("CREATE INDEX mt_doc_organization_idx_yet_another_name ON documents_duplicated_fields.mt_doc_organization USING btree (yet_another_name DESC);",
            ddl(Organization::class.java, "mt_doc_organization_idx_yet_another_name"))
    }

    @Test
    fun can_override_field_type_selection_on_the_attribute() {
        assertEquals("timestamp", fields(Organization::class.java).single { it.member.path == "time" }.pgType)
    }

    @Test
    fun can_override_with_MartenRegistry() {
        storeOptions { it.document(Organization::class.java) { m -> m.duplicate("time2") { o -> o.pgType("timestamp") } } }

        store.storage.applyAllConfiguredChangesToDatabase()

        // the column is time_2: JasperFx's ToTableAlias splits before a digit. "timestamp" is the catalog's "timestamp without time zone", so the two columns read alike and the store sees no difference
        assertEquals("timestamp without time zone", columns(Organization::class.java)["time_2"])
        assertEquals("timestamp", configured(Organization::class.java).columnFor("time_2")!!.type)
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** Marten reads through `Query<Target>().Where(x => x.Inner.Number == …)`; here the column is read by SQL. */
    @Test
    fun duplicate_and_search_off_of_deep_accessor_by_number() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.duplicate("inner.number") } }
        val targets = nestedTargets()
        for (target in targets) session.store(target)
        session.saveChanges()

        val third = targets[2]
        val found = session.query(IndexTarget::class.java, "where d.innernumber = ?", third.inner!!.number)
        assertTrue(found.any { it!!.id == third.id })
    }

    @Test
    fun duplicate_and_search_off_of_deep_accessor_by_enum() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.duplicate("inner.color") } }
        val targets = nestedTargets()
        for (target in targets) session.store(target)
        session.saveChanges()

        val third = targets[2]
        val found = session.query(IndexTarget::class.java, "where d.innercolor = ?", third.inner!!.color.ordinal)
        assertTrue(found.any { it!!.id == third.id })
    }

    /** Marten also asserts its LINQ command's text (`innerdate = :p0`), which is the query nodes'. */
    @Test
    fun duplicate_and_search_off_of_deep_accessor_by_date() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.duplicate("inner.date") } }
        val targets = nestedTargets()
        for (target in targets) session.store(target)
        session.saveChanges()

        val third = targets[2]
        val found = session.query(IndexTarget::class.java, "where d.innerdate = ?::timestamp", third.inner!!.date.toString())
        assertTrue(found.any { it!!.id == third.id })
    }

    @Test
    fun Bug_1931_duplicated_deep_enum_field_with_string_storage() {
        storeOptions {
            it.duplicatedFieldEnumStorage(EnumStorage.AS_STRING).duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(false)
                .document(Application::class.java) { m ->
                    m.addSubClassHierarchy(ApplicationSubclass::class.java).ginIndexJsonData().duplicate("applicationNumber").duplicate("status.statusType")
                        .hiloSettings { h -> h.maxLo(100) }
                }
        }

        val first = listOf(Application(applicationNumber = "foo", status = Status(statusType = StatusType.UNKNOWN)), Application())
        store.bulkInsert(first)
        store.bulkInsert(listOf(Application(status = Status(statusType = StatusType.STATUS_TWO)), ApplicationSubclass("more")))

        assertEquals(listOf("foo|UNKNOWN", null, "|STATUS_TWO", null),
            rows("select application_number || '|' || statusstatus_type from documents_duplicated_fields.mt_doc_application order by id").map { it }.let { read ->
                // a null in either column makes the row's text null: read them apart for the two rows that have a status
                listOf(read[0], read[1], rows("select '|' || statusstatus_type from documents_duplicated_fields.mt_doc_application order by id")[2], read[3])
            })
        assertEquals("character varying", columns(Application::class.java)["statusstatus_type"])
        assertNotNull(session.query(Application::class.java, "order by d.id limit 1").firstOrNull())
    }

    @Test
    fun Bug_1931_duplicated_deep_enum_field_with_int_storage() {
        storeOptions {
            it.duplicatedFieldEnumStorage(EnumStorage.AS_INTEGER).duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(false)
                .document(Application::class.java) { m ->
                    m.addSubClassHierarchy(ApplicationSubclass::class.java).ginIndexJsonData().duplicate("applicationNumber").duplicate("status.statusType")
                        .hiloSettings { h -> h.maxLo(100) }
                }
        }

        store.bulkInsert(listOf(Application(status = Status(statusType = StatusType.STATUS_ONE)), Application()))
        store.bulkInsert(listOf(Application(status = Status(statusType = StatusType.UNKNOWN)), Application()))

        assertEquals(listOf("1", null, "0", null), rows("select statusstatus_type::text from documents_duplicated_fields.mt_doc_application order by id"))
        assertEquals("integer", columns(Application::class.java)["statusstatus_type"])
    }

    // ============================================================ Marten: CoreTests/Storage/Identification/closed_shape_duplicated_fields_tests.cs

    @Test
    fun duplicated_column_round_trips_via_query() {
        storeOptions { it.document(DfDoc::class.java) { m -> m.duplicate("name") } }
        val id = UUID.randomUUID()
        session.store(DfDoc(id, "alice"))
        session.saveChanges()

        val found = store.querySession().use { it.query(DfDoc::class.java, "where d.name = ?", "alice") }.single()!!
        assertEquals(id, found.id)
        assertEquals("alice", found.name)
    }

    @Test
    fun duplicated_column_can_filter_via_index_friendly_predicate() {
        storeOptions { it.document(DfDoc::class.java) { m -> m.duplicate("name") } }
        session.store(DfDoc(UUID.randomUUID(), "alice"), DfDoc(UUID.randomUUID(), "bob"), DfDoc(UUID.randomUUID(), "alice"))
        session.saveChanges()

        assertEquals(2, store.querySession().use { it.query(DfDoc::class.java, "where d.name = ?", "alice") }.size)
    }

    @Test
    fun null_member_value_writes_DBNull_to_the_column() {
        storeOptions { it.document(DfNullableDoc::class.java) { m -> m.duplicate("optionalName") } }
        val id = UUID.randomUUID()
        session.store(DfNullableDoc(id, null))
        session.saveChanges()

        assertEquals(id, store.querySession().use { it.query(DfNullableDoc::class.java, "where d.optional_name is null") }.single()!!.id)
    }

    @Test
    fun duplicated_enum_member_is_written_as_string_when_AsString() {
        storeOptions { it.duplicatedFieldEnumStorage(EnumStorage.AS_STRING).document(DfEnumDoc::class.java) { m -> m.duplicate("color") } }
        val id = UUID.randomUUID()
        session.store(DfEnumDoc(id, DfColor.RED))
        session.saveChanges()

        assertEquals(id, store.querySession().use { it.query(DfEnumDoc::class.java, "where d.color = ?", "RED") }.single()!!.id)
    }

    /** A computed index over a member adds no column: the save writes the document and nothing else. */
    @Test
    fun only_for_searching_columns_are_not_written_by_save() {
        storeOptions { it.document(DfDoc::class.java) { m -> m.index("name") } }
        val id = UUID.randomUUID()
        session.store(DfDoc(id, "indexed"))
        session.saveChanges()

        assertEquals("indexed", store.querySession().use { it.load(DfDoc::class.java, id) }!!.name)
        assertFalse(columns(DfDoc::class.java).containsKey("name"))
    }

    @Test
    fun duplicated_column_named_after_reserved_keyword_is_quoted_on_write() {
        storeOptions { it.document(DfReservedDoc::class.java) { m -> m.duplicate("offset") } }
        val id = UUID.randomUUID()
        session.store(DfReservedDoc(id, 1))
        session.saveChanges()
        session.store(DfReservedDoc(id, 2))
        session.saveChanges()
        assertEquals("2", cell(DfReservedDoc::class.java, "\"offset\"", id))

        store.bulkInsert(listOf(DfReservedDoc(id, 3)), BulkInsertMode.OVERWRITE_EXISTING)
        store.bulkInsert(listOf(DfReservedDoc(id, 4)), BulkInsertMode.IGNORE_DUPLICATES)

        assertEquals(id, store.querySession().use { it.query(DfReservedDoc::class.java, "where d.\"offset\" = ?", 3) }.single()!!.id)
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals("CREATE INDEX mt_doc_dfreserveddoc_idx_offset ON documents_duplicated_fields.mt_doc_dfreserveddoc USING btree (\"offset\");",
            ddl(DfReservedDoc::class.java, "mt_doc_dfreserveddoc_idx_offset"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // ============================================================ Marten: DocumentDbTests/Bugs/DuplicatedFields

    private fun storeEnumDocs(storage: EnumStorage?) {
        storeOptions {
            if (storage != null) it.duplicatedFieldEnumStorage(storage)
            it.document(NullableEnumDoc::class.java) { m -> m.duplicate("color").duplicate("inner.color").duplicate("inner.number") }
        }
    }

    /** Bug_1155_null_duplicate_fields.cs */
    @Test
    fun when_enum_is_null_due_to_nullable_type() {
        storeEnumDocs(null)
        val doc = NullableEnumDoc(UUID.randomUUID(), color = null, inner = NullableEnumInner(DfColor.BLUE, 3))
        session.store(doc)
        session.saveChanges()

        assertNull(cell(NullableEnumDoc::class.java, "color", doc.id))
        assertEquals("2", cell(NullableEnumDoc::class.java, "innercolor", doc.id))
        assertNull(session.load(NullableEnumDoc::class.java, doc.id)!!.color)
    }

    @Test
    fun when_enum_is_null_due_to_nesting() {
        storeEnumDocs(null)
        val doc = NullableEnumDoc(UUID.randomUUID(), color = DfColor.GREEN, inner = null)
        session.store(doc)
        session.saveChanges()

        assertEquals("1", cell(NullableEnumDoc::class.java, "color", doc.id))
        assertNull(cell(NullableEnumDoc::class.java, "innercolor", doc.id))
    }

    @Test
    fun when_string_enum_is_null_due_to_nullable_type() {
        storeEnumDocs(EnumStorage.AS_STRING)
        val doc = NullableEnumDoc(UUID.randomUUID(), color = null, inner = NullableEnumInner(DfColor.BLUE, 3))
        session.store(doc)
        session.saveChanges()

        assertNull(cell(NullableEnumDoc::class.java, "color", doc.id))
        assertEquals("BLUE", cell(NullableEnumDoc::class.java, "innercolor", doc.id))
    }

    @Test
    fun when_string_enum_is_null_due_to_nesting() {
        storeEnumDocs(EnumStorage.AS_STRING)
        val doc = NullableEnumDoc(UUID.randomUUID(), color = DfColor.GREEN, inner = null)
        session.store(doc)
        session.saveChanges()

        assertEquals("GREEN", cell(NullableEnumDoc::class.java, "color", doc.id))
        assertNull(cell(NullableEnumDoc::class.java, "innercolor", doc.id))
    }

    @Test
    fun when_field_is_not_null_due_to_nesting() {
        storeEnumDocs(null)
        val doc = NullableEnumDoc(UUID.randomUUID(), inner = NullableEnumInner(DfColor.RED, 11))
        session.store(doc)
        session.saveChanges()

        assertEquals("11", cell(NullableEnumDoc::class.java, "innernumber", doc.id))
    }

    @Test
    fun when_field_is_null_due_to_nesting() {
        storeEnumDocs(null)
        val doc = NullableEnumDoc(UUID.randomUUID(), inner = null)
        session.store(doc)
        session.saveChanges()

        assertNull(cell(NullableEnumDoc::class.java, "innernumber", doc.id))
    }

    @Test
    fun when_bulk_inserting_and_field_is_null_due_to_nesting() {
        storeEnumDocs(null)
        val docs = listOf(NullableEnumDoc(UUID.randomUUID(), inner = null), NullableEnumDoc(UUID.randomUUID(), inner = NullableEnumInner(DfColor.GREEN, 5)))
        store.bulkInsert(docs)

        assertNull(cell(NullableEnumDoc::class.java, "innernumber", docs[0].id))
        assertEquals("5", cell(NullableEnumDoc::class.java, "innernumber", docs[1].id))
        assertEquals("1", cell(NullableEnumDoc::class.java, "innercolor", docs[1].id))
    }

    /** Bug_1841_float_as_duplicated_field.cs */
    @Test
    fun let_it_work() {
        storeOptions { it.document(FloatDoc::class.java) { m -> m.duplicate("value") } }
        val doc = FloatDoc(UUID.randomUUID(), 12.5f)
        session.store(doc)
        session.saveChanges()
        store.bulkInsert(listOf(FloatDoc(UUID.randomUUID(), 0.25f)))

        assertEquals("real", columns(FloatDoc::class.java)["value"])
        assertEquals("12.5", cell(FloatDoc::class.java, "value", doc.id))
        assertEquals(listOf("0.25", "12.5"), rows("select value::text from documents_duplicated_fields.mt_doc_floatdoc order by value"))
    }

    /** Bug_2169_concurrency_error.cs */
    @Test
    fun there_should_be_no_error() {
        storeOptions { it.document(VersionedObject::class.java) { m -> m.duplicate("someIntData").useOptimisticConcurrency(true) } }
        val created = VersionedObject(UUID.randomUUID().toString(), 0)
        store.lightweightSession().use { s -> s.store(created); s.saveChanges() }

        val rehydrated = store.lightweightSession().use { it.load(VersionedObject::class.java, created.id) }!!
        rehydrated.someIntData = 9
        store.lightweightSession().use { s -> s.store(rehydrated); s.saveChanges() }

        assertEquals("9", cell(VersionedObject::class.java, "some_int_data", created.id))
    }

    /** Bug_931_duplicate_field_att_not_working_for_array_or_list.cs */
    @Test
    fun can_create_for_array() {
        storeOptions { it.registerDocumentType(AnnotatedArrays::class.java) }
        val doc = AnnotatedArrays(UUID.randomUUID(), array = arrayOf("a", "b"), list = arrayListOf("c"))
        session.store(doc)
        session.saveChanges()

        assertEquals("character varying[]", columns(AnnotatedArrays::class.java)["array"])
        assertEquals("{a,b}", cell(AnnotatedArrays::class.java, "\"array\"", doc.id))
    }

    @Test
    fun can_create_for_list() {
        storeOptions { it.registerDocumentType(AnnotatedArrays::class.java) }
        val doc = AnnotatedArrays(UUID.randomUUID(), array = null, list = arrayListOf("c", "d e"))
        session.store(doc)
        session.saveChanges()
        store.bulkInsert(listOf(AnnotatedArrays(UUID.randomUUID(), list = arrayListOf("bulk"))))

        assertEquals("character varying[]", columns(AnnotatedArrays::class.java)["list"])
        assertEquals("{c,\"d e\"}", cell(AnnotatedArrays::class.java, "list", doc.id))
        assertNull(cell(AnnotatedArrays::class.java, "\"array\"", doc.id))
        assertEquals(listOf("{bulk}"), rows("select list::text from documents_duplicated_fields.mt_doc_annotatedarrays where list = '{bulk}'"))
    }

    /** Bug_957_duplicating_a_string_array.cs: a second store adds the column to the table the first made. */
    @Test
    fun works_just_fine_on_the_first_cut() {
        storeOptions { it.registerDocumentType(HistoryDoc::class.java) }
        val doc = HistoryDoc(UUID.randomUUID(), arrayOf("https://one.example", "https://two.example"))
        session.store(doc)
        session.saveChanges()

        val store2 = separateStore {
            it.autoCreate(AutoCreate.CREATE_OR_UPDATE).document(HistoryDoc::class.java) { m -> m.duplicate("urlHistory") { o -> o.pgType("text[]") } }
        }
        store2.lightweightSession().use { s -> s.store(HistoryDoc(UUID.randomUUID(), arrayOf("https://three.example"))); s.saveChanges() }

        assertEquals("text[]", columns(HistoryDoc::class.java)["url_history"])
        assertEquals("{https://one.example,https://two.example}", cell(HistoryDoc::class.java, "url_history", doc.id), "the rows that were there are filled")
    }

    /** Bug_986_duplicated_fields_with_int_array.cs */
    @Test
    fun can_insert_new_docs() {
        storeOptions { it.document(IntArrayDoc::class.java) { m -> m.duplicate("numbers") } }
        val doc = IntArrayDoc(UUID.randomUUID(), intArrayOf(1, 2, 3))
        session.insert(doc)
        session.saveChanges()
        val bulk = IntArrayDoc(UUID.randomUUID(), intArrayOf())
        store.bulkInsert(listOf(bulk))

        assertEquals("integer[]", columns(IntArrayDoc::class.java)["numbers"])
        assertEquals("{1,2,3}", cell(IntArrayDoc::class.java, "numbers", doc.id))
        assertEquals("{}", cell(IntArrayDoc::class.java, "numbers", bulk.id))
    }

    /** Bug_PR_3702_list_index_compile_error.cs */
    @Test
    fun can_create_array_duplicate_column_on_a_list_field() {
        storeOptions {
            it.document(TagListDoc::class.java) { m -> m.duplicate("tags") { o -> o.pgType("text[]").index { i -> i.method = IndexMethod.GIN } } }
        }
        val doc = TagListDoc(UUID.randomUUID(), arrayListOf("red", "green"))
        session.store(doc)
        session.saveChanges()

        assertEquals("text[]", columns(TagListDoc::class.java)["tags"])
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals("CREATE INDEX mt_doc_taglistdoc_idx_tags ON documents_duplicated_fields.mt_doc_taglistdoc USING gin (tags);", ddl(TagListDoc::class.java, "mt_doc_taglistdoc_idx_tags"))
        assertEquals(listOf(doc.id.toString()), rows("select id::text from documents_duplicated_fields.mt_doc_taglistdoc where tags @> array['green']"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** Bug_1975_bulk_insert_of_nested_guid.cs: `can_bulk_insert` and `can_bulk_insert_sync`, which are one call here. */
    @Test
    fun can_bulk_insert() {
        storeOptions { it.document(NestedGuidParent::class.java) { m -> m.duplicate("nested.someId") } }
        val docs = listOf(NestedGuidParent(UUID.randomUUID(), NestedGuid(UUID.randomUUID())), NestedGuidParent(UUID.randomUUID(), null))
        store.bulkInsert(docs)

        assertEquals("uuid", columns(NestedGuidParent::class.java)["nestedsome_id"])
        assertEquals(docs[0].nested!!.someId.toString(), cell(NestedGuidParent::class.java, "nestedsome_id", docs[0].id))
        assertNull(cell(NestedGuidParent::class.java, "nestedsome_id", docs[1].id))
    }

    // ============================================================ Marten: DocumentDbTests/Bugs/Schema

    /** Bug_1002_new_duplicate_field_write_patch_syntax_error.cs */
    @Test
    fun update_patch_should_not_contain_double_semicolon() {
        storeOptions { it.autoCreate(AutoCreate.CREATE_OR_UPDATE).registerDocumentType(Bug1002::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()
        session.store(Bug1002("one", "first"), Bug1002("two", null))
        session.saveChanges()

        val store2 = separateStore { it.document(Bug1002::class.java) { m -> m.duplicate("name") } }
        val sql = updateSql(store2)
        assertFalse(sql.contains(";;"), sql)
        assertTrue(sql.contains("alter table documents_duplicated_fields.mt_doc_bug1002 add column name varchar NULL;update documents_duplicated_fields.mt_doc_bug1002 set \"name\" = data ->> 'name';"), sql)

        // and the migration fills the column for the rows that were there
        store2.storage.applyAllConfiguredChangesToDatabase()
        assertEquals(listOf("first", null), rows("select name from documents_duplicated_fields.mt_doc_bug1002 order by id"))
        store2.storage.assertDatabaseMatchesConfiguration()
    }

    /** Bug_127_do_not_recreate_a_table_with_duplicated_string_field_Tests.cs */
    @Test
    fun does_not_recreate_the_table() {
        storeOptions { it.registerDocumentType(Team::class.java) }
        session.store(Team(UUID.randomUUID(), "Warriors"), Team(UUID.randomUUID(), "Spurs"), Team(UUID.randomUUID(), "Thunder"))
        session.saveChanges()
        val table = rows("select 'documents_duplicated_fields.mt_doc_team'::regclass::oid::text").single()

        val store2 = separateStore { it.autoCreate(AutoCreate.ALL).registerDocumentType(Team::class.java) }
        assertEquals(3, store2.querySession().use { it.query(Team::class.java, "where d.name is not null") }.size)
        assertEquals(table, rows("select 'documents_duplicated_fields.mt_doc_team'::regclass::oid::text").single(), "the same table, not one created again")
    }

    // ============================================================ Marten: DocumentDbTests/Bugs/DuplicatedFields/Bug_4916 and Bug_5777

    /** Marten queries the sub-class through LINQ; the column a sub-class's member fills is read by SQL here. */
    @Test
    fun subclass_query_on_a_duplicated_field_round_trips() {
        storeOptions {
            it.document(Smurf::class.java) { m -> m.addSubClass(PapaSmurf::class.java).duplicate("ability").duplicate(PapaSmurf::class.java, "isVillageLeader") }
        }
        val papa = PapaSmurf(isVillageLeader = true).also { it.id = UUID.randomUUID(); it.ability = "leads" }
        val plain = Smurf(UUID.randomUUID(), "sings")
        session.store(papa, plain)
        session.saveChanges()

        assertEquals("true", cell(Smurf::class.java, "is_village_leader", papa.id))
        assertNull(cell(Smurf::class.java, "is_village_leader", plain.id), "a row of the parent class has no such member")
        assertEquals("sings", cell(Smurf::class.java, "ability", plain.id))
        assertEquals(listOf(papa.id), session.query(PapaSmurf::class.java, "where d.is_village_leader = true and d.mt_doc_type = 'papa_smurf'").map { it!!.id })
    }

    @Test
    fun subclass_query_on_nested_duplicated_fields_round_trips() {
        storeOptions {
            it.document(Smurf::class.java) { m ->
                m.addSubClass(PapaSmurf::class.java).duplicate(PapaSmurf::class.java, "home.village").duplicate(PapaSmurf::class.java, "home.roof.colour")
            }
        }
        val papa = PapaSmurf(home = SmurfHome("Smurf Village", SmurfRoof("red"))).also { it.id = UUID.randomUUID() }
        val homeless = PapaSmurf().also { it.id = UUID.randomUUID() }
        val plain = Smurf(UUID.randomUUID())
        session.store(papa, homeless, plain)
        session.saveChanges()
        store.bulkInsert(listOf(PapaSmurf(home = SmurfHome("Bulk Village", null)).also { it.id = UUID.randomUUID() }))

        assertEquals("Smurf Village", cell(Smurf::class.java, "homevillage", papa.id))
        assertEquals("red", cell(Smurf::class.java, "homeroofcolour", papa.id))
        assertNull(cell(Smurf::class.java, "homevillage", homeless.id))
        assertNull(cell(Smurf::class.java, "homeroofcolour", plain.id))
        assertEquals(listOf("Bulk Village"), rows("select homevillage from documents_duplicated_fields.mt_doc_smurf where homeroofcolour is null and homevillage is not null"))
    }

    // ============================================================ Marten: LinqTests/Internals/DuplicatedFieldTests.cs

    @Test
    fun create_table_column_for_non_indexed_search() {
        val column = field(IndexUser::class.java, "firstName").toColumn()
        assertEquals("first_name", column.name)
        assertEquals("varchar", column.type)
    }

    /** Marten's `upsert_argument_defaults` reads the argument of an upsert function Marten 10 no longer has; what is left is the column. */
    @Test
    fun upsert_argument_defaults() {
        val field = field(IndexUser::class.java, "firstName")
        assertEquals("first_name", field.columnName)
        assertEquals("varchar", field.pgType)
        assertEquals("?", field.placeholder)
    }

    @Test
    fun sql_locator_with_default_column_name() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.duplicate("firstName").index("firstName") { i -> i.named("by_first_name") } } }
        // Marten's TypedLocator of a duplicated field is its column: what an index over the member is over
        assertEquals(listOf("(first_name)"), (configured(IndexUser::class.java).indexFor("by_first_name") as ComputedIndex).columns)
    }

    /** Marten's `sql_locator_with_custom_column_name` sets `ColumnName`, which the mapping does not offer: not ported, listed. */
    @Test
    fun enum_field() {
        val field = field(IndexTarget::class.java, "color")
        assertEquals("integer", field.pgType)
        assertEquals("\"color\" = CAST(data ->> 'color' as integer)", field.updateFragment)
    }

    @Test
    fun enum_field_allows_null() {
        val field = field(NullableEnumDoc::class.java, "color")
        assertEquals("integer", field.pgType)
        assertFalse(field.notNull)
    }

    @Test
    fun storage_is_set_when_passed_in() {
        assertEquals("\"color\" = CAST(data ->> 'color' as integer)", field(IndexTarget::class.java, "color").updateFragment)
        assertEquals("\"color\" = data ->> 'color'",
            field(IndexTarget::class.java, "color", serialization = { it.enumStorage(EnumStorage.AS_STRING) }).updateFragment)
    }

    @Test
    fun pg_type_is_used_for_string() {
        for (pgType in listOf(null, "varchar", "text")) {
            assertEquals("\"string\" = data ->> 'string'", field(IndexTarget::class.java, "string", pgType).updateFragment)
        }
    }

    @Test
    fun pg_type_is_used_for_guid() {
        assertEquals("\"user_id\" = CAST(data ->> 'userId' as uuid)", field(IndexTarget::class.java, "userId").updateFragment)
        assertEquals("\"user_id\" = CAST(data ->> 'userId' as uuid)", field(IndexTarget::class.java, "userId", "uuid").updateFragment)
        assertEquals("\"user_id\" = CAST(data ->> 'userId' as text)", field(IndexTarget::class.java, "userId", "text").updateFragment)
    }

    @Test
    fun pg_type_is_used_for_string_array() {
        assertEquals("\"tags\" = CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'tags' as jsonb))) as varchar[])", field(DfKinds::class.java, "tags").updateFragment)
        assertEquals("\"tags\" = CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'tags' as jsonb))) as varchar[])",
            field(DfKinds::class.java, "tags", "varchar[]").updateFragment)
        assertEquals("\"tags\" = CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'tags' as jsonb))) as text[])",
            field(DfKinds::class.java, "tags", "text[]").updateFragment)
    }

    @Test
    fun pg_type_is_used_for_string_list() {
        assertEquals("\"tag_list\" = CAST(data ->> 'tagList' as jsonb)", field(DfKinds::class.java, "tagList").updateFragment)
        assertEquals("\"tag_list\" = CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'tagList' as jsonb))) as varchar[])",
            field(DfKinds::class.java, "tagList", "varchar[]").updateFragment)
        assertEquals("\"tag_list\" = CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'tagList' as jsonb))) as text[])",
            field(DfKinds::class.java, "tagList", "text[]").updateFragment)
    }

    @Test
    fun store_options_schema_name_is_used_for_timestamp() {
        // Marten's function reads the text cut to microseconds, inside the CASE of `the_fill_of_each_kind_is_martens_selector`
        val public = field(IndexTarget::class.java, "date").updateFragment
        assertTrue(public.startsWith("\"date\" = CASE WHEN public.mt_immutable_timestamp(regexp_replace(data ->> 'date', "), public)
        val other = field(IndexTarget::class.java, "date", schema = "myergen").updateFragment
        assertEquals(public.replace("public.mt_immutable_timestamp(", "myergen.mt_immutable_timestamp("), other)
        assertTrue(other.contains("myergen.mt_immutable_timestamp(") && !other.contains("public."), other)
    }

    @Test
    fun store_options_schema_name_is_used_for_timestamptz() {
        val public = field(DfKinds::class.java, "stamp").updateFragment
        assertTrue(public.startsWith("\"stamp\" = CASE WHEN public.mt_immutable_timestamptz(regexp_replace(data ->> 'stamp', "), public)
        val other = field(DfKinds::class.java, "stamp", schema = "myergen").updateFragment
        assertEquals(public.replace("public.mt_immutable_timestamptz(", "myergen.mt_immutable_timestamptz("), other)
        assertTrue(other.contains("myergen.mt_immutable_timestamptz(") && !other.contains("public."), other)
    }

    /** The JVM's default casing writes the name as declared, which is .NET's camel case; snake case is the other the store has. */
    @Test
    fun store_options_serializer_with_casing() {
        assertEquals("\"user_id\" = CAST(data ->> 'userId' as uuid)", field(IndexTarget::class.java, "userId").updateFragment)
        assertEquals("\"user__id\" = CAST(data ->> 'user_id' as uuid)",
            field(IndexTarget::class.java, "userId", serialization = { it.casing(Casing.SNAKE_CASE) }).updateFragment,
            "the column is named for the stored name, as Marten's is")
    }

    // ============================================================ Marten: PatchingTests/Patching/Bug_5295_patch_updates_duplicated_columns.cs

    private fun bug5295() {
        storeOptions {
            it.document(Bug5295Doc::class.java) { m ->
                m.alias("doc5295").duplicate("status").duplicate("aliasedStatus").duplicate("copy").duplicate("statusCode").duplicate("job.progress")
            }
        }
    }

    private fun seed(configure: (Bug5295Doc) -> Unit): UUID {
        val doc = Bug5295Doc(UUID.randomUUID())
        configure(doc)
        store.lightweightSession().use { s -> s.store(doc); s.saveChanges() }
        return doc.id
    }

    private fun patched(id: UUID, patch: (net.jasperfx.documents.PatchExpression<Bug5295Doc>) -> Unit) {
        store.lightweightSession().use { s -> patch(s.patch<Bug5295Doc>(id)); s.saveChanges() }
    }

    private fun count5295(where: String, value: Any): Int = store.querySession().use { it.query(Bug5295Doc::class.java, where, value) }.size

    @Test
    fun the_straightforward_case_already_worked() {
        bug5295()
        val id = seed { it.status = "open" }

        patched(id) { it.set("status", "done") }

        assertEquals("done", store.querySession().use { it.load(Bug5295Doc::class.java, id) }!!.status)
        assertEquals(1, count5295("where d.status = ?", "done"))
    }

    @Test
    fun an_aliased_member_is_matched_by_its_serialized_name() {
        bug5295()
        val id = seed { it.aliasedStatus = "open" }
        assertEquals("open", cell(Bug5295Doc::class.java, "st", id), "the column is named for the stored name")

        patched(id) { it.set("aliasedStatus", "done") }

        assertEquals("done", store.querySession().use { it.load(Bug5295Doc::class.java, id) }!!.aliasedStatus)
        assertEquals(1, count5295("where d.st = ?", "done"))
    }

    @Test
    fun patching_a_parent_refreshes_a_deeper_duplicated_column() {
        bug5295()
        val id = seed { it.job = JobState(1) }

        patched(id) { it.set("job", JobState(42)) }

        assertEquals(42, store.querySession().use { it.load(Bug5295Doc::class.java, id) }!!.job.progress)
        assertEquals(1, count5295("where d.jobprogress = ?", 42))
    }

    @Test
    fun the_destination_of_a_duplicate_operation_is_refreshed() {
        bug5295()
        val id = seed { it.status = "open"; it.copy = "stale" }

        patched(id) { it.duplicate("status", "copy") }

        assertEquals("open", store.querySession().use { it.load(Bug5295Doc::class.java, id) }!!.copy)
        assertEquals(1, count5295("where d.copy = ?", "open"))
    }

    @Test
    fun a_prefix_neighbour_is_not_confused_for_the_duplicated_member() {
        bug5295()
        val id = seed { it.status = "open"; it.statusCode = "A1" }

        patched(id) { it.set("statusCode", "B2") }

        assertEquals(1, count5295("where d.status_code = ?", "B2"))
        assertEquals(1, count5295("where d.status = ?", "open"))
        assertEquals("open", cell(Bug5295Doc::class.java, "status", id))
    }

    // ============================================================ Marten: ValueTypeTests/*/duplicated_value_type_field_operations.cs

    private fun valueTypes() {
        storeOptions { it.document(DfKinds::class.java) { m -> m.duplicate("customer").duplicate("sku") } }
    }

    @Test
    fun store_a_document_smoke_test() {
        valueTypes()
        val doc = DfKinds(UUID.randomUUID(), customer = CustomerNumber(UUID.randomUUID()), sku = DfSku("AB-1"))
        session.store(doc)
        session.saveChanges()

        assertEquals("uuid", columns(DfKinds::class.java)["customer"])
        assertEquals("character varying", columns(DfKinds::class.java)["sku"])
        assertEquals(doc.customer!!.value.toString(), cell(DfKinds::class.java, "customer", doc.id))
        assertEquals("AB-1", cell(DfKinds::class.java, "sku", doc.id))
    }

    @Test
    fun load_document() {
        valueTypes()
        val doc = DfKinds(UUID.randomUUID(), customer = CustomerNumber(UUID.randomUUID()), sku = DfSku("AB-2"))
        session.store(doc)
        session.saveChanges()

        val loaded = store.querySession().use { it.load(DfKinds::class.java, doc.id) }!!
        assertEquals(doc.customer, loaded.customer)
        assertEquals("AB-2", loaded.sku!!.code)
    }

    @Test
    fun load_many() {
        valueTypes()
        val docs = (1..3).map { DfKinds(UUID.randomUUID(), customer = CustomerNumber(UUID.randomUUID()), sku = DfSku("AB-$it")) }
        session.store(*docs.toTypedArray())
        session.saveChanges()
        store.bulkInsert(listOf(DfKinds(UUID.randomUUID(), customer = null, sku = DfSku("bulk"))))

        val loaded = store.querySession().use { it.loadMany(DfKinds::class.java, docs.map { d -> d.id }) }
        assertEquals(docs.map { it.customer }.toSet(), loaded.map { it.customer }.toSet())
        assertEquals(listOf("bulk"), rows("select sku from documents_duplicated_fields.mt_doc_dfkinds where customer is null"))
    }

    // ============================================================ the JVM's own

    private fun targetsOf(count: Int): List<IndexTarget> = (1..count).map {
        IndexTarget(id = UUID.randomUUID(), number = it, userId = UUID.randomUUID(), flag = it % 2 == 0, string = "String $it", stringField = "Field $it",
            color = IndexColor.entries[it % 3], date = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(it.toLong()))
    }

    private fun nestedTargets(): List<IndexTarget> = targetsOf(10).onEach { target ->
        target.inner = IndexTarget(number = target.number * 100, color = target.color, date = target.date.plusSeconds(3600))
    }

    private val everyKind: List<String> = listOf(
        "string", "letter", "flag", "tiny", "small", "number", "large", "single", "wide", "amount", "huge", "guid", "color", "moment", "local", "stamp",
        "day", "clock", "span", "tags", "counts", "ids", "tagList", "numberList", "colorList", "inner.name", "inner.size", "inner.color", "inner.date",
        "inner.deeper.code", "customer", "sku")

    private fun kinds(builder: StoreOptions.Builder) {
        builder.document(DfKinds::class.java) { m -> for (path in everyKind) m.duplicate(path) }
    }

    private val guid: UUID = UUID.fromString("0f8fad5b-d9cb-469f-a165-70867728950e")

    private fun full(id: UUID = UUID.randomUUID()): DfKinds = DfKinds(
        id = id, string = "text", letter = 'x', flag = true, tiny = 7, small = 300, number = 42, large = 9_000_000_000L, single = 1.5f, wide = 2.25,
        amount = BigDecimal("12.50"), huge = BigInteger("12345678901234567890"), guid = guid, color = DfColor.GREEN,
        moment = Instant.parse("2026-03-04T05:06:07Z"), local = LocalDateTime.parse("2026-03-04T05:06:07"), stamp = OffsetDateTime.parse("2026-03-04T05:06:07+02:00"),
        day = LocalDate.parse("2026-03-04"), clock = LocalTime.parse("05:06:07"), span = Duration.parse("PT2H3M4.5S"),
        tags = arrayOf("a", "b c", "say \"hi\"", "back\\slash", "{x,y}"), counts = intArrayOf(1, 2, 3), ids = arrayOf(guid),
        tagList = arrayListOf("a", "b"), numberList = arrayListOf(1, 2), colorList = arrayListOf(DfColor.GREEN, DfColor.BLUE),
        inner = DfInner("nested", 5, DfColor.BLUE, Instant.parse("2026-03-04T05:06:08Z"), DfDeeper("deep")),
        customer = CustomerNumber(guid), sku = DfSku("AB-1"))

    /** Each column of [DfKinds], the expression that reads it as text, and what it holds for [full]. */
    private val expected: List<Triple<String, String, String>> = listOf(
        Triple("string", "string", "text"), Triple("letter", "letter", "x"), Triple("flag", "flag", "true"), Triple("tiny", "tiny", "7"),
        Triple("small", "small", "300"), Triple("number", "number", "42"), Triple("large", "large", "9000000000"), Triple("single", "single", "1.5"),
        Triple("wide", "wide", "2.25"), Triple("amount", "amount", "12.50"), Triple("huge", "huge", "12345678901234567890"),
        Triple("guid", "guid", "0f8fad5b-d9cb-469f-a165-70867728950e"), Triple("color", "color", "1"), Triple("moment", "moment", "2026-03-04 05:06:07"),
        Triple("local", "local", "2026-03-04 05:06:07"), Triple("stamp", "stamp at time zone 'UTC'", "2026-03-04 03:06:07"), Triple("day", "day", "2026-03-04"),
        Triple("clock", "clock", "05:06:07"), Triple("span", "span", "02:03:04.5"),
        Triple("tags", "tags", "{a,\"b c\",\"say \\\"hi\\\"\",\"back\\\\slash\",\"{x,y}\"}"), Triple("counts", "counts", "{1,2,3}"),
        Triple("ids", "ids", "{0f8fad5b-d9cb-469f-a165-70867728950e}"), Triple("tag_list", "tag_list", "[\"a\", \"b\"]"),
        Triple("number_list", "number_list", "[1, 2]"), Triple("color_list", "color_list", "[1, 2]"), Triple("innername", "innername", "nested"),
        Triple("innersize", "innersize", "5"), Triple("innercolor", "innercolor", "2"), Triple("innerdate", "innerdate", "2026-03-04 05:06:08"),
        Triple("innerdeepercode", "innerdeepercode", "deep"), Triple("customer", "customer", "0f8fad5b-d9cb-469f-a165-70867728950e"),
        Triple("sku", "sku", "AB-1"))

    private fun assertFull(id: UUID, path: String) {
        for ((column, expression, value) in expected) assertEquals(value, cell(DfKinds::class.java, expression, id), "$column after $path")
    }

    private fun assertEmpty(id: UUID, path: String) {
        val nulls = expected.map { it.first } - setOf("letter", "flag", "tiny", "small", "number", "large", "single", "wide")
        for (column in nulls) assertNull(cell(DfKinds::class.java, column, id), "$column after $path")
        assertEquals("a|f|0|0|0|0|0|0", cell(DfKinds::class.java, "concat_ws('|', letter, flag, tiny, small, number, large, single, wide)", id), path)
    }

    @Test
    fun every_kind_of_member_has_the_column_type_marten_gives_its_dotnet_twin() {
        storeOptions(::kinds)
        store.storage.applyAllConfiguredChangesToDatabase()

        val columns = columns(DfKinds::class.java)
        val duplicated = columns.keys.toList().let { it.subList(it.indexOf("mt_dotnet_type") + 1, it.size) }
        assertEquals(expected.map { it.first }, duplicated, "the duplicated columns follow the metadata columns, in the order declared")
        assertEquals(
            listOf("character varying", "text", "boolean", "smallint", "smallint", "integer", "bigint", "real", "double precision", "numeric", "numeric", "uuid",
                "integer", "timestamp without time zone", "timestamp without time zone", "timestamp with time zone", "date", "time without time zone", "interval",
                "character varying[]", "integer[]", "uuid[]", "jsonb", "jsonb", "jsonb", "character varying", "integer", "integer",
                "timestamp without time zone", "character varying", "uuid", "character varying"),
            duplicated.map { columns.getValue(it) })
        for (column in duplicated) assertTrue(existing(DfKinds::class.java).hasIndex("mt_doc_dfkinds_idx_$column"), "the index on $column")
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun store_insert_and_update_fill_every_column_from_the_document() {
        storeOptions(::kinds)

        val stored = full()
        session.store(stored)
        session.saveChanges()
        assertFull(stored.id, "store")

        val inserted = full()
        session.insert(inserted)
        session.saveChanges()
        assertFull(inserted.id, "insert")

        val empty = DfKinds(UUID.randomUUID())
        session.insert(empty)
        session.saveChanges()
        assertEmpty(empty.id, "insert")

        // update: the empty one takes every value, and the full one loses them
        session.update(full(empty.id).also { it.version = empty.version })
        session.update(DfKinds(inserted.id).also { it.version = inserted.version })
        session.saveChanges()
        assertFull(empty.id, "update")
        assertEmpty(inserted.id, "update")

        // store over a row: the upsert's excluded values
        session.store(DfKinds(stored.id))
        session.saveChanges()
        assertEmpty(stored.id, "store over a row")
    }

    @Test
    fun bulk_insert_fills_every_column_in_each_mode() {
        storeOptions(::kinds)

        for (mode in BulkInsertMode.entries) {
            val docs = listOf(full(), DfKinds(UUID.randomUUID()))
            store.bulkInsert(docs, mode)
            assertFull(docs[0].id, "bulk insert $mode")
            assertEmpty(docs[1].id, "bulk insert $mode")
        }

        // over rows that are there: overwrite swaps them, ignore leaves them
        val a = full()
        val b = DfKinds(UUID.randomUUID())
        store.bulkInsert(listOf(a, b))
        store.bulkInsert(listOf(DfKinds(a.id), full(b.id)), BulkInsertMode.IGNORE_DUPLICATES)
        assertFull(a.id, "ignore duplicates"); assertEmpty(b.id, "ignore duplicates")
        store.bulkInsert(listOf(DfKinds(a.id), full(b.id)), BulkInsertMode.OVERWRITE_EXISTING)
        assertEmpty(a.id, "overwrite existing"); assertFull(b.id, "overwrite existing")

        // overwrite if the version matches: the one that names the stored version goes in, the stale one is skipped
        val stale = full(a.id).also { it.version = UUID.randomUUID() }
        val current = DfKinds(b.id).also { it.version = store.querySession().use { s -> s.load(DfKinds::class.java, b.id) }!!.version }
        store.bulkInsert(listOf(stale, current), BulkInsertMode.OVERWRITE_IF_VERSION_MATCHES)
        assertEmpty(a.id, "a stale version"); assertEmpty(b.id, "the stored version")
    }

    /** What a write binds and what the fill reads out of the stored document are the same value, for every kind. */
    @Test
    fun a_column_added_to_a_table_with_rows_is_filled_with_what_a_write_gives() {
        storeOptions { it.registerDocumentType(DfKinds::class.java) }
        val doc = full()
        val empty = DfKinds(UUID.randomUUID())
        session.store(doc, empty)
        session.saveChanges()
        assertFalse(columns(DfKinds::class.java).containsKey("string"))

        val store2 = separateStore { kinds(it.autoCreate(AutoCreate.CREATE_OR_UPDATE)) }
        store2.storage.applyAllConfiguredChangesToDatabase()

        store = store2
        assertFull(doc.id, "the backfill")
        // the fill of an array reads a JSON null as no elements, in Marten too: an empty array where a write stores null
        for ((column, expression, _) in expected) {
            val held = cell(DfKinds::class.java, expression, empty.id)
            when (column) {
                "letter" -> assertEquals("a", held)
                "flag" -> assertEquals("false", held)
                "tiny", "small", "number", "large", "single", "wide" -> assertEquals("0", held, column)
                "tags", "counts", "ids" -> assertEquals("{}", held, column)
                else -> assertNull(held, column)
            }
        }
        store2.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun a_patch_refreshes_the_columns_of_the_members_it_touches_and_no_others() {
        storeOptions(::kinds)
        val doc = full()
        session.store(doc)
        session.saveChanges()
        // make the columns stale, so a column the patch leaves alone is seen to be left alone
        execute("update documents_duplicated_fields.mt_doc_dfkinds set string = 'stale', number = -1, innersize = -1, innername = 'stale', tags = '{stale}'")

        session.patch<DfKinds>(doc.id).set("string", "patched").increment("inner.size", 10).append("tags", "more")
        session.saveChanges()

        assertEquals("patched", cell(DfKinds::class.java, "string", doc.id))
        assertEquals("15", cell(DfKinds::class.java, "innersize", doc.id))
        assertEquals("{a,\"b c\",\"say \\\"hi\\\"\",\"back\\\\slash\",\"{x,y}\",more}", cell(DfKinds::class.java, "tags", doc.id))
        assertEquals("-1", cell(DfKinds::class.java, "number", doc.id), "number was not patched")
        assertEquals("stale", cell(DfKinds::class.java, "innername", doc.id), "inner.name is a neighbour of inner.size, not a part of it")

        // a patch of the parent refreshes everything under it, and a delete empties the column
        session.patch<DfKinds>(doc.id).set("inner", DfInner("again", 1, DfColor.RED, null, null)).delete("guid")
        session.saveChanges()
        assertEquals("again|1|0", cell(DfKinds::class.java, "concat_ws('|', innername, innersize, innercolor)", doc.id))
        assertNull(cell(DfKinds::class.java, "innerdate", doc.id))
        assertNull(cell(DfKinds::class.java, "innerdeepercode", doc.id))
        assertNull(cell(DfKinds::class.java, "guid", doc.id))

        // a patch that touches no duplicated member is one statement, as before
        val statements = sql.statements().size
        session.patch<DfKinds>(doc.id).set("version", UUID.randomUUID())
        session.saveChanges()
        assertFalse(sql.statements().drop(statements).any { it.contains("update documents_duplicated_fields.mt_doc_dfkinds as d set \"") }, "no refresh statement")
    }

    /**
     * Marten's selector for every kind but a date, a time and a duration, where the fill gives what a write gives
     * (`NpgsqlMoments`): Marten's function reads the text cut to microseconds, and .NET's two extremes are infinity.
     */
    @Test
    fun the_fill_of_each_kind_is_martens_selector() {
        val all = fields(DfKinds::class.java, schema = "s") { m -> for (path in everyKind) m.duplicate(path) }.associate { it.columnName to it.updateFragment }
        fun cut(text: String) = "regexp_replace($text, '(\\.[0-9]{6})[0-9]+', '\\1')"
        fun moment(column: String, text: String, function: String = "mt_immutable_timestamp", type: String = "TIMESTAMP", zone: String = ""): String {
            val typed = "s.$function(${cut(text)})"
            return "\"$column\" = CASE WHEN $typed = $type '0001-01-01 00:00:00$zone' AND $text !~ '\\.[0-9]*[1-9]' THEN $type '-infinity' " + // sql-gate: an expected fragment, from this test's constants
                "WHEN $typed = $type '9999-12-31 23:59:59.999999$zone' AND $text ~ '\\.9999999' THEN $type 'infinity' " + // sql-gate: an expected fragment, from this test's constants
                "WHEN $typed < $type '2000-01-01 00:00:00$zone' AND $text ~ '\\.[0-9]{6}[1-9]' THEN $typed + INTERVAL '1 microsecond' ELSE $typed END" // sql-gate: an expected fragment, from this test's constants
        }
        assertEquals("\"moment\" = CASE WHEN s.mt_immutable_timestamp(regexp_replace(data ->> 'moment', '(\\.[0-9]{6})[0-9]+', '\\1')) = TIMESTAMP '0001-01-01 00:00:00' " +
            "AND data ->> 'moment' !~ '\\.[0-9]*[1-9]' THEN TIMESTAMP '-infinity' " +
            "WHEN s.mt_immutable_timestamp(regexp_replace(data ->> 'moment', '(\\.[0-9]{6})[0-9]+', '\\1')) = TIMESTAMP '9999-12-31 23:59:59.999999' " +
            "AND data ->> 'moment' ~ '\\.9999999' THEN TIMESTAMP 'infinity' " +
            "WHEN s.mt_immutable_timestamp(regexp_replace(data ->> 'moment', '(\\.[0-9]{6})[0-9]+', '\\1')) < TIMESTAMP '2000-01-01 00:00:00' " +
            "AND data ->> 'moment' ~ '\\.[0-9]{6}[1-9]' THEN s.mt_immutable_timestamp(regexp_replace(data ->> 'moment', '(\\.[0-9]{6})[0-9]+', '\\1')) + INTERVAL '1 microsecond' " +
            "ELSE s.mt_immutable_timestamp(regexp_replace(data ->> 'moment', '(\\.[0-9]{6})[0-9]+', '\\1')) END", all["moment"], "written out once, as the store sends it")
        assertEquals(mapOf(
            "string" to "\"string\" = data ->> 'string'",
            "letter" to "\"letter\" = CAST(data ->> 'letter' as text)",
            "flag" to "\"flag\" = CAST(data ->> 'flag' as boolean)",
            "tiny" to "\"tiny\" = CAST(data ->> 'tiny' as smallint)",
            "small" to "\"small\" = CAST(data ->> 'small' as smallint)",
            "number" to "\"number\" = CAST(data ->> 'number' as integer)",
            "large" to "\"large\" = CAST(data ->> 'large' as bigint)",
            "single" to "\"single\" = CAST(data ->> 'single' as real)",
            "wide" to "\"wide\" = CAST(data ->> 'wide' as double precision)",
            "amount" to "\"amount\" = CAST(data ->> 'amount' as decimal)",
            "huge" to "\"huge\" = CAST(data ->> 'huge' as decimal)",
            "guid" to "\"guid\" = CAST(data ->> 'guid' as uuid)",
            "color" to "\"color\" = CAST(data ->> 'color' as integer)",
            "moment" to moment("moment", "data ->> 'moment'"),
            "local" to moment("local", "data ->> 'local'"),
            "stamp" to moment("stamp", "data ->> 'stamp'", "mt_immutable_timestamptz", "TIMESTAMPTZ", "+00"),
            "day" to "\"day\" = CASE s.mt_immutable_date(data ->> 'day') WHEN DATE '0001-01-01' THEN DATE '-infinity' WHEN DATE '9999-12-31' THEN DATE 'infinity' " +
                "ELSE s.mt_immutable_date(data ->> 'day') END",
            "clock" to "\"clock\" = s.mt_immutable_time(regexp_replace(data ->> 'clock', '(\\.[0-9]{6})[0-9]+', '\\1'))",
            "span" to "\"span\" = CAST(regexp_replace(data ->> 'span', '(\\.[0-9]{6})[0-9]+', '\\1') as interval)",
            "tags" to "\"tags\" = CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'tags' as jsonb))) as varchar[])",
            "counts" to "\"counts\" = CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'counts' as jsonb))) as integer[])",
            "ids" to "\"ids\" = CAST(ARRAY(SELECT jsonb_array_elements_text(CAST(data ->> 'ids' as jsonb))) as uuid[])",
            "tag_list" to "\"tag_list\" = CAST(data ->> 'tagList' as jsonb)",
            "number_list" to "\"number_list\" = CAST(data ->> 'numberList' as jsonb)",
            "color_list" to "\"color_list\" = CAST(data ->> 'colorList' as jsonb)",
            "innername" to "\"innername\" = data -> 'inner' ->> 'name'",
            "innersize" to "\"innersize\" = CAST(data -> 'inner' ->> 'size' as integer)",
            "innercolor" to "\"innercolor\" = CAST(data -> 'inner' ->> 'color' as integer)",
            "innerdate" to moment("innerdate", "data -> 'inner' ->> 'date'"),
            "innerdeepercode" to "\"innerdeepercode\" = data -> 'inner' -> 'deeper' ->> 'code'",
            "customer" to "\"customer\" = CAST(data ->> 'customer' as uuid)",
            "sku" to "\"sku\" = data ->> 'sku'",
        ), all)
    }

    /** Where Marten's selector and Marten's write disagree, the fill gives what the write gives (the lead's call on the node). */
    @Test
    fun an_enum_duplicated_in_another_storage_than_the_serializers_is_filled_with_what_a_write_gives() {
        // the document holds the integer, the column the name
        val asName = field(DfEnumDoc::class.java, "color", duplicatedEnumStorage = EnumStorage.AS_STRING)
        assertEquals("varchar", asName.pgType)
        assertEquals("\"color\" = CAST(CASE data ->> 'color' WHEN '0' THEN 'RED' WHEN '1' THEN 'GREEN' WHEN '2' THEN 'BLUE' END as varchar)", asName.updateFragment)
        // the document holds the name, the column the integer
        val asNumber = field(DfEnumDoc::class.java, "color", serialization = { it.enumStorage(EnumStorage.AS_STRING) }, duplicatedEnumStorage = EnumStorage.AS_INTEGER)
        assertEquals("integer", asNumber.pgType)
        assertEquals("\"color\" = CAST(CASE data ->> 'color' WHEN 'RED' THEN 0 WHEN 'GREEN' THEN 1 WHEN 'BLUE' THEN 2 END as integer)", asNumber.updateFragment)

        for (names in listOf(true, false)) {
            val configure = Consumer<StoreOptions.Builder> {
                if (names) it.duplicatedFieldEnumStorage(EnumStorage.AS_STRING)
                else it.serialization { s -> s.enumStorage(EnumStorage.AS_STRING) }.duplicatedFieldEnumStorage(EnumStorage.AS_INTEGER)
            }
            storeOptions { configure.accept(it); it.registerDocumentType(DfEnumDoc::class.java).registerDocumentType(DfKinds::class.java) }
            val doc = DfEnumDoc(UUID.randomUUID(), DfColor.BLUE)
            val lists = DfKinds(UUID.randomUUID(), colorList = arrayListOf(DfColor.RED, DfColor.BLUE))
            session.store(doc, lists)
            session.saveChanges()

            // the backfill
            val store2 = separateStore {
                configure.accept(it)
                it.autoCreate(AutoCreate.CREATE_OR_UPDATE).document(DfEnumDoc::class.java) { m -> m.duplicate("color") }
                    .document(DfKinds::class.java) { m -> m.duplicate("colorList").duplicate("color") }
            }
            store2.storage.applyAllConfiguredChangesToDatabase()
            store = store2
            val blue = if (names) "BLUE" else "2"
            assertEquals(blue, cell(DfEnumDoc::class.java, "color", doc.id), "the backfill")

            // a write, a bulk insert and a patch's refresh
            val written = DfEnumDoc(UUID.randomUUID(), DfColor.BLUE)
            val bulk = DfEnumDoc(UUID.randomUUID(), DfColor.BLUE)
            store.lightweightSession().use { s -> s.store(written); s.saveChanges() }
            store.bulkInsert(listOf(bulk))
            store.lightweightSession().use { s -> s.patch<DfEnumDoc>(doc.id).set("color", DfColor.GREEN); s.saveChanges() }
            assertEquals(blue, cell(DfEnumDoc::class.java, "color", written.id), "a write")
            assertEquals(blue, cell(DfEnumDoc::class.java, "color", bulk.id), "a bulk insert")
            assertEquals(if (names) "GREEN" else "1", cell(DfEnumDoc::class.java, "color", doc.id), "the refresh after a patch")
            // a list of enums is the member's JSON whatever the duplicated storage, as in Marten
            assertEquals(if (names) "[0, 2]" else "[\"RED\", \"BLUE\"]", cell(DfKinds::class.java, "color_list", lists.id))
        }
    }

    @Test
    fun an_instant_in_a_timestamp_with_time_zone_column_is_filled_with_its_own_offset() {
        val tz = fields(DfKinds::class.java, withoutTimeZone = false) { m -> m.duplicate("moment").duplicate("stamp") }
        assertEquals(listOf("timestamp with time zone", "timestamp with time zone"), tz.map { it.pgType })
        assertTrue(tz[0].updateFragment.startsWith("\"moment\" = CASE WHEN public.mt_immutable_timestamptz(regexp_replace(data ->> 'moment', ") &&
            !tz[0].updateFragment.contains("mt_immutable_timestamp("), "Marten's selector here is mt_immutable_timestamp: ${tz[0].updateFragment}")
        assertEquals(tz[0].updateFragment.replace("moment", "stamp"), tz[1].updateFragment)

        storeOptions { it.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(false).registerDocumentType(DfKinds::class.java) }
        val doc = DfKinds(UUID.randomUUID(), moment = Instant.parse("2026-03-04T05:06:07Z"))
        session.store(doc)
        session.saveChanges()
        val store2 = separateStore {
            it.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(false).autoCreate(AutoCreate.CREATE_OR_UPDATE)
                .document(DfKinds::class.java) { m -> m.duplicate("moment") }
        }
        store2.storage.applyAllConfiguredChangesToDatabase()
        store = store2

        val written = DfKinds(UUID.randomUUID(), moment = Instant.parse("2026-03-04T05:06:07Z"))
        val bulk = DfKinds(UUID.randomUUID(), moment = Instant.parse("2026-03-04T05:06:07Z"))
        store.lightweightSession().use { s -> s.store(written); s.saveChanges() }
        store.bulkInsert(listOf(bulk))

        assertEquals("timestamp with time zone", columns(DfKinds::class.java)["moment"])
        // read in a session whose zone is not UTC: the instant is the same whatever the zone
        for (id in listOf(doc.id, written.id, bulk.id)) {
            assertEquals("2026-03-04 05:06:07", cell(DfKinds::class.java, "moment at time zone 'UTC'", id))
        }
    }

    /**
     * The lead's call on the node: a `LocalDateTime` has no instant, so the store keeps none in a
     * `timestamp with time zone` column. Marten 10.7.0 refuses the write of such a member (Npgsql takes no `DateTime`
     * of `Kind = Unspecified` for the column); here the declaration is refused, when the store is built.
     */
    @Test
    fun a_local_date_time_in_a_timestamp_with_time_zone_column_is_refused_when_the_store_is_built() {
        fun refused(configure: Consumer<StoreOptions.Builder>): String =
            assertThrows(InvalidDocumentException::class.java) { storeOptions(false, configure) }.message!!

        // through the setting
        val setting = refused { it.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(false).document(DfKinds::class.java) { m -> m.duplicate("local") } }
        assertTrue(setting.contains("'local'") && setting.contains("timestamp with time zone") && setting.contains("LocalDateTime has no time zone"), setting)
        assertTrue(setting.contains("an Instant or an OffsetDateTime") && setting.contains("duplicatedFieldUseTimestampWithoutTimeZoneForDateTime"), setting)

        // through a column type of the application's, under either name of the type, and as an array's element
        for (pgType in listOf("timestamp with time zone", "timestamptz", "TIMESTAMPTZ(3)")) {
            val named = refused { it.document(DfKinds::class.java) { m -> m.duplicate("local") { f -> f.pgType(pgType) } } }
            assertTrue(named.contains("'local'") && named.contains(pgType), named)
        }
        val elements = refused { it.document(DfLocalTimes::class.java) { m -> m.duplicate("times") { f -> f.pgType("timestamptz[]") } } }
        assertTrue(elements.contains("'times'"), elements)

        // an Instant and an OffsetDateTime have an instant, and a LocalDateTime keeps its column without a zone
        storeOptions { it.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(false).document(DfKinds::class.java) { m -> m.duplicate("moment").duplicate("stamp") } }
        assertEquals("timestamp with time zone", configured(DfKinds::class.java).columnFor("moment")!!.type)
        storeOptions { it.document(DfKinds::class.java) { m -> m.duplicate("local") } }
        assertEquals("timestamp without time zone", configured(DfKinds::class.java).columnFor("local")!!.type)
        val doc = DfKinds(UUID.randomUUID(), local = LocalDateTime.parse("2026-03-04T05:06:07"))
        session.store(doc)
        session.saveChanges()
        assertEquals("2026-03-04 05:06:07", cell(DfKinds::class.java, "local", doc.id))
    }

    private class DfTimes(val name: String, val at: LocalDateTime, val clock: LocalTime, val span: Duration, val moment: String, val clockColumn: String,
                          val spanColumn: String, val stamp: OffsetDateTime = at.atOffset(ZoneOffset.UTC)) {
        val day: String = when (at.toLocalDate()) {
            LocalDate.of(1, 1, 1) -> "-infinity"
            LocalDate.of(9999, 12, 31) -> "infinity"
            else -> at.toLocalDate().toString()
        }
        fun document(id: UUID = UUID.randomUUID()) =
            DfKinds(id, moment = at.toInstant(ZoneOffset.UTC), local = at, stamp = stamp, day = at.toLocalDate(), clock = clock, span = span)
    }

    /** The dates and times Npgsql does not send as they are, and what a .NET store's write leaves for each (measured by the interop harness). */
    private val dfTimes = listOf(
        DfTimes(".NET's earliest", LocalDateTime.parse("0001-01-01T00:00:00"), LocalTime.MIDNIGHT, Duration.ZERO, "-infinity", "00:00:00", "00:00:00"),
        DfTimes(".NET's latest", LocalDateTime.parse("9999-12-31T23:59:59.9999999"), LocalTime.parse("23:59:59.9999999"), Duration.parse("PT2H3M4.1234567S"),
            "infinity", "23:59:59.999999", "02:03:04.123456", stamp = OffsetDateTime.parse("9999-12-31T18:59:59.9999999-05:00")),
        DfTimes("a tick after .NET's earliest", LocalDateTime.parse("0001-01-01T00:00:00.0000001"), LocalTime.MIDNIGHT, Duration.ZERO,
            "0001-01-01 00:00:00.000001", "00:00:00", "00:00:00"),
        DfTimes("a tick before .NET's latest", LocalDateTime.parse("9999-12-31T23:59:59.9999998"), LocalTime.MIDNIGHT, Duration.ZERO,
            "9999-12-31 23:59:59.999999", "00:00:00", "00:00:00"),
        DfTimes("a seventh digit after 2000", LocalDateTime.parse("2026-03-04T05:06:07.1234567"), LocalTime.parse("05:06:07.1234567"), Duration.parse("-PT1H0.0000015S"),
            "2026-03-04 05:06:07.123456", "05:06:07.123456", "-01:00:00.000001"),
        DfTimes("a seventh digit before 2000", LocalDateTime.parse("1999-12-31T23:59:59.1234567"), LocalTime.parse("00:00:00.0000009"), Duration.parse("PT0.0000019S"),
            "1999-12-31 23:59:59.123457", "00:00:00", "00:00:00.000001"),
        DfTimes("digits below a tick only, before 2000", LocalDateTime.parse("1999-12-31T23:59:59.123456089"), LocalTime.parse("05:06:07.123456789"),
            Duration.parse("PT0.000001999S"), "1999-12-31 23:59:59.123456", "05:06:07.123456", "00:00:00.000001"))

    private fun assertTimes(times: DfTimes, id: UUID, path: String) {
        val what = "${times.name}, $path"
        assertEquals(times.moment, cell(DfKinds::class.java, "moment", id), "moment, $what")
        assertEquals(times.moment, cell(DfKinds::class.java, "local", id), "local, $what")
        assertEquals(times.moment, cell(DfKinds::class.java, "stamp at time zone 'UTC'", id), "stamp, $what")
        assertEquals(times.day, cell(DfKinds::class.java, "day", id), "day, $what")
        assertEquals(times.clockColumn, cell(DfKinds::class.java, "clock", id), "clock, $what")
        assertEquals(times.spanColumn, cell(DfKinds::class.java, "span", id), "span, $what")
    }

    private val timeMembers = listOf("moment", "local", "stamp", "day", "clock", "span")

    /**
     * The lead's call on the node (question 47d6bd248da3): a column a .NET store also writes holds what Npgsql sends.
     * .NET's two extremes (0001-01-01 at 00:00:00, 9999-12-31 at 23:59:59.9999999), and no other value, are
     * `-infinity` and `infinity` in a `date`, a `timestamp` and a `timestamp with time zone` column; a time is cut
     * to microseconds as Npgsql cuts its ticks. On every write path, and in the fill.
     */
    @Test
    fun dotnets_two_extremes_are_infinity_and_a_time_is_cut_as_npgsql_cuts_it_on_every_write_path() {
        storeOptions { it.document(DfKinds::class.java) { m -> for (path in timeMembers) m.duplicate(path) } }

        for (times in dfTimes) {
            val stored = times.document()
            val inserted = times.document()
            val updated = DfKinds(UUID.randomUUID())
            session.store(stored)
            session.insert(inserted)
            session.store(updated)
            session.saveChanges()
            session.update(times.document(updated.id).also { it.version = updated.version })
            session.saveChanges()
            assertTimes(times, stored.id, "store")
            assertTimes(times, inserted.id, "insert")
            assertTimes(times, updated.id, "update")

            for (mode in BulkInsertMode.entries) {
                val copied = times.document()
                store.bulkInsert(listOf(copied), mode)
                assertTimes(times, copied.id, "bulk insert $mode")
            }
            val overwritten = DfKinds(UUID.randomUUID())
            store.bulkInsert(listOf(overwritten))
            store.bulkInsert(listOf(times.document(overwritten.id)), BulkInsertMode.OVERWRITE_EXISTING)
            assertTimes(times, overwritten.id, "bulk insert over a row")
        }
    }

    @Test
    fun the_fill_gives_dotnets_two_extremes_as_infinity_and_cuts_a_time_as_a_write_does() {
        storeOptions { it.registerDocumentType(DfKinds::class.java) }
        val documents = dfTimes.map { it.document() }
        session.store(*documents.toTypedArray())
        session.saveChanges()

        val store2 = separateStore { it.autoCreate(AutoCreate.CREATE_OR_UPDATE).document(DfKinds::class.java) { m -> for (path in timeMembers) m.duplicate(path) } }
        store2.storage.applyAllConfiguredChangesToDatabase()
        store = store2
        for ((times, document) in dfTimes.zip(documents)) assertTimes(times, document.id, "the fill")

        // the refresh after a patch reads the stored document with the same expressions
        val patched = DfKinds(UUID.randomUUID())
        store.lightweightSession().use { s -> s.store(patched); s.saveChanges() }
        for (times in dfTimes) {
            store.lightweightSession().use { s ->
                s.patch<DfKinds>(patched.id).set("moment", times.at.toInstant(ZoneOffset.UTC)).set("local", times.at).set("stamp", times.stamp)
                    .set("day", times.at.toLocalDate()).set("clock", times.clock).set("span", times.span)
                s.saveChanges()
            }
            assertTimes(times, patched.id, "the refresh after a patch")
        }
    }

    private val postgresEpoch: LocalDateTime = LocalDateTime.of(2000, 1, 1, 0, 0)

    /**
     * Npgsql's rule, written out from .NET's arithmetic and apart from the store's code: a time is the 100 ns ticks
     * since 2000-01-01 (.NET reads no more than seven digits of a second), divided by ten toward zero.
     */
    private fun asNpgsqlSends(at: LocalDateTime): LocalDateTime {
        val ticks = Math.floorDiv(Duration.between(postgresEpoch, at).toNanos(), 100L)
        return postgresEpoch.plus(ticks / 10, java.time.temporal.ChronoUnit.MICROS)
    }

    private fun microsAsNpgsqlSends(nanos: Long): Long = (nanos / 100) / 10

    /**
     * The lead's condition on the node (question 3e39b67110b4): the fill equals the write, by SQL, over a table of
     * fractions of a second (none, six digits, a seventh digit of 0 and of 1 to 9, eight and nine digits, before and
     * after 2000, the last tick before 2000-01-01 and the first after), for a `timestamp`, a
     * `timestamp with time zone`, a `time` and an `interval` column. And the write is Npgsql's.
     */
    @Test
    fun the_fill_equals_the_write_for_every_fraction_of_a_second() {
        storeOptions { it.document(DfKinds::class.java) { m -> for (path in timeMembers) m.duplicate(path) } }

        val fractions = listOf("", ".5", ".123456", ".12345609", ".123456099", ".12345678", ".123456789", ".999999", ".9999999", ".99999999", ".999999999") +
            (1..9).map { ".123456$it" }
        val times = (listOf("2026-03-04T05:06:07", "1985-07-08T09:10:11").flatMap { second -> fractions.map { second + it } } +
            listOf("1999-12-31T23:59:59.9999999", "1999-12-31T23:59:59.999999999", "1999-12-31T23:59:59.999999", "2000-01-01T00:00:00",
                "2000-01-01T00:00:00.0000001", "2000-01-01T00:00:00.000000099", "2000-01-01T00:00:00.000001")).map(LocalDateTime::parse)
        val documents = times.mapIndexed { i, at ->
            val ofDay = Duration.ofNanos(at.toLocalTime().toNanoOfDay())
            DfKinds(UUID.randomUUID(), moment = at.toInstant(ZoneOffset.UTC), local = at, stamp = at.atOffset(if (i % 2 == 0) ZoneOffset.UTC else ZoneOffset.ofHoursMinutes(5, 30)),
                day = at.toLocalDate(), clock = at.toLocalTime(), span = if (i % 2 == 0) ofDay else ofDay.negated())
        }
        session.store(*documents.toTypedArray())
        session.saveChanges()

        // the write is what Npgsql sends
        for ((at, document) in times.zip(documents)) {
            val local = asNpgsqlSends(at)
            val instant = asNpgsqlSends(LocalDateTime.ofInstant(document.stamp!!.toInstant(), ZoneOffset.UTC))
            val clock = microsAsNpgsqlSends(at.toLocalTime().toNanoOfDay())
            val span = microsAsNpgsqlSends(document.span!!.abs().toNanos()).let { if (document.span!!.isNegative) -it else it }
            assertEquals("true", cell(DfKinds::class.java, "moment = '$local'::timestamp and local = '$local'::timestamp", document.id), "moment and local, $at") // sql-gate: a time this test computed
            assertEquals("true", cell(DfKinds::class.java, "stamp = '${instant}Z'::timestamptz", document.id), "stamp, $at") // sql-gate: a time this test computed
            assertEquals("true", cell(DfKinds::class.java, "clock = '00:00'::time + $clock * interval '1 microsecond'", document.id), "clock, $at") // sql-gate: a number this test computed
            assertEquals("true", cell(DfKinds::class.java, "span = $span * interval '1 microsecond'", document.id), "span, $at") // sql-gate: a number this test computed
        }

        // the fill of each column, evaluated over the rows the writes left
        val fills = fields(DfKinds::class.java, schema = "documents_duplicated_fields") { m -> for (path in timeMembers) m.duplicate(path) }
        assertEquals(timeMembers, fills.map { it.columnName })
        for (fill in fills) {
            val selector = fill.updateFragment.removePrefix("\"${fill.columnName}\" = ")
            val counts = rows("select count(*)::text || ' ' || count(*) filter (where \"${fill.columnName}\" is distinct from $selector)::text " + // sql-gate: the store's own fill fragment and column
                "from documents_duplicated_fields.mt_doc_dfkinds")
            assertEquals("${documents.size} 0", counts.single(), "rows, and rows whose ${fill.columnName} is not what its fill gives")
        }
    }

    /** Java's own extremes are not .NET's: none is taken for an infinity, and what PostgreSQL does not hold is refused at the call, the value in no message. */
    @Test
    fun javas_own_extremes_are_refused_and_never_taken_for_infinity() {
        storeOptions { it.document(DfKinds::class.java) { m -> for (path in timeMembers) m.duplicate(path) } }

        val outside = listOf<Pair<String, DfKinds>>(
            "LocalDate.MIN" to DfKinds(UUID.randomUUID(), day = LocalDate.MIN),
            "LocalDate.MAX" to DfKinds(UUID.randomUUID(), day = LocalDate.MAX),
            "a day before 4713 BC" to DfKinds(UUID.randomUUID(), day = LocalDate.of(-4713, 12, 31)),
            "LocalDateTime.MIN" to DfKinds(UUID.randomUUID(), local = LocalDateTime.MIN),
            "LocalDateTime.MAX" to DfKinds(UUID.randomUUID(), local = LocalDateTime.MAX),
            "a time after 294276 AD" to DfKinds(UUID.randomUUID(), local = LocalDateTime.of(294277, 1, 1, 0, 0)),
            "an Instant after 294276 AD" to DfKinds(UUID.randomUUID(), moment = LocalDateTime.of(294277, 1, 1, 0, 0).toInstant(ZoneOffset.UTC)),
            "an Instant before 4713 BC" to DfKinds(UUID.randomUUID(), moment = LocalDateTime.of(-4713, 12, 31, 0, 0).toInstant(ZoneOffset.UTC)),
            "OffsetDateTime.MIN" to DfKinds(UUID.randomUUID(), stamp = OffsetDateTime.MIN),
            "OffsetDateTime.MAX" to DfKinds(UUID.randomUUID(), stamp = OffsetDateTime.MAX))
        for ((name, document) in outside) {
            val inSession = assertThrows(IllegalArgumentException::class.java, {
                store.lightweightSession().use { s -> s.store(document); s.saveChanges() }
            }, name)
            assertTrue(inSession.message!!.contains("outside what a PostgreSQL column of type"), "$name: ${inSession.message}")
            val member = listOfNotNull(document.day, document.local, document.moment, document.stamp).single()
            assertTrue(!inSession.message!!.contains(member.toString()), "the value is in no message: ${inSession.message}")
            val inBulk = assertThrows(IllegalArgumentException::class.java, { store.bulkInsert(listOf(document)) }, name)
            assertTrue(inBulk.message!!.contains("outside what a PostgreSQL column of type"), "$name: ${inBulk.message}")
            assertNull(store.querySession().use { s -> s.load(DfKinds::class.java, document.id) }, "$name left nothing")
        }

        // Instant.MIN and Instant.MAX are outside what a date and a time of the JDK hold, so the serializer cannot write the document at all
        for (instant in listOf(Instant.MIN, Instant.MAX)) {
            val document = DfKinds(UUID.randomUUID(), moment = instant)
            assertThrows(RuntimeException::class.java) { store.lightweightSession().use { s -> s.store(document); s.saveChanges() } }
            assertThrows(RuntimeException::class.java) { store.bulkInsert(listOf(document)) }
            assertNull(store.querySession().use { s -> s.load(DfKinds::class.java, document.id) })
        }

        // the first and the last day PostgreSQL holds through the driver are days, not infinities
        val first = DfKinds(UUID.randomUUID(), day = LocalDate.of(-4712, 1, 1), local = LocalDateTime.of(-4712, 1, 1, 0, 0))
        val last = DfKinds(UUID.randomUUID(), day = LocalDate.of(5874897, 12, 31), local = LocalDateTime.of(294276, 12, 31, 23, 59, 59, 999_999_000))
        session.store(first, last)
        session.saveChanges()
        store.bulkInsert(listOf(DfKinds(UUID.randomUUID(), day = first.day, local = first.local), DfKinds(UUID.randomUUID(), day = last.day, local = last.local)))
        assertEquals("4", cell(DfKinds::class.java, "(select count(*) from documents_duplicated_fields.mt_doc_dfkinds where isfinite(day) and isfinite(local) " +
            "and day in (DATE '4713-01-01 BC', DATE '5874897-12-31') and local in (TIMESTAMP '4713-01-01 00:00:00 BC', TIMESTAMP '294276-12-31 23:59:59.999999'))", first.id))
    }

    @Test
    fun the_two_settings_follow_marten() {
        // the duplicated enum storage is the serializer's unless it is set
        assertEquals("varchar", field(DfEnumDoc::class.java, "color", serialization = { it.enumStorage(EnumStorage.AS_STRING) }).pgType)
        assertEquals("integer", field(DfEnumDoc::class.java, "color").pgType)

        val options = StoreOptions.builder(NoDatabase).serialization { it.enumStorage(EnumStorage.AS_STRING) }.build()
        assertEquals(EnumStorage.AS_STRING, options.duplicatedFieldEnumStorage)
        assertTrue(options.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime)
        // a second store with another serializer setting still follows its serializer
        assertEquals(EnumStorage.AS_INTEGER, options.toBuilder().serialization { it.enumStorage(EnumStorage.AS_INTEGER) }.build().duplicatedFieldEnumStorage)

        val set = options.toBuilder().duplicatedFieldEnumStorage(EnumStorage.AS_INTEGER).duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(false).build()
        assertEquals(EnumStorage.AS_INTEGER, set.duplicatedFieldEnumStorage)
        assertEquals(EnumStorage.AS_INTEGER, set.toBuilder().build().duplicatedFieldEnumStorage)
        assertFalse(set.toBuilder().build().duplicatedFieldUseTimestampWithoutTimeZoneForDateTime)
    }

    @Test
    fun a_member_duplicated_twice_is_one_column() {
        val twice = fields(DfDoc::class.java) { m -> m.duplicate("name") { it.notNull() }.duplicate("name") { it.pgType("text") } }.single()
        assertEquals("text", twice.pgType)
        assertFalse(twice.notNull, "the later duplicate gives the nullability, as Marten's does")

        val kept = fields(DfDoc::class.java) { m -> m.duplicate("name") { it.pgType("text").notNull() }.duplicate("name") { it.notNull() } }.single()
        assertEquals("text", kept.pgType, "a later duplicate that names no type leaves the type")
        assertTrue(kept.notNull)

        storeOptions { it.document(DfDoc::class.java) { m -> m.duplicate("name").duplicate("name") { o -> o.index { i -> i.isUnique = true } } } }
        val table = configured(DfDoc::class.java)
        assertEquals(1, table.indexes.size, "one index, which the second declaration configured")
        assertTrue((table.indexes.single() as IndexDefinition).isUnique)
    }

    @Test
    fun a_unique_index_over_duplicated_fields_is_an_index_on_their_columns() {
        storeOptions {
            it.registerDocumentType(UniqueUserByColumns::class.java)
            it.document(DfDoc::class.java) { m -> m.uniqueIndexNamed("names_are_unique", UniqueIndexType.DUPLICATED_FIELD, "name") }
            it.registerDocumentType(TenantedPerson::class.java)
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals("CREATE UNIQUE INDEX mt_doc_uniqueuserbycolumns_idx_user_name ON documents_duplicated_fields.mt_doc_uniqueuserbycolumns USING btree (user_name);",
            ddl(UniqueUserByColumns::class.java, "mt_doc_uniqueuserbycolumns_idx_user_name"), "no _uidx_ in the name, as in Marten")
        assertEquals("CREATE UNIQUE INDEX fullname ON documents_duplicated_fields.mt_doc_uniqueuserbycolumns USING btree (first_name, surname);", ddl(UniqueUserByColumns::class.java, "fullname"))
        assertEquals("CREATE UNIQUE INDEX names_are_unique ON documents_duplicated_fields.mt_doc_dfdoc USING btree (name);", ddl(DfDoc::class.java, "names_are_unique"))
        // unique within a tenant: tenant_id is the last column, whatever the mapping says about leading with it
        assertEquals("CREATE UNIQUE INDEX mt_doc_tenantedperson_idx_email ON documents_duplicated_fields.mt_doc_tenantedperson USING btree (email, tenant_id);",
            ddl(TenantedPerson::class.java, "mt_doc_tenantedperson_idx_email"))
        store.storage.assertDatabaseMatchesConfiguration()

        session.store(UniqueUserByColumns(UUID.randomUUID(), "one", "Ada", "Lovelace"))
        session.saveChanges()
        val refused = assertThrows(DocumentAlreadyExistsException::class.java) {
            store.lightweightSession().use { s -> s.store(UniqueUserByColumns(UUID.randomUUID(), "two", "Ada", "Lovelace")); s.saveChanges() }
        }
        assertEquals(UniqueUserByColumns::class.java, refused.documentType)
        assertEquals("23505", generateSequence<Throwable>(refused) { it.cause }.filterIsInstance<SQLException>().first().sqlState)

        store.lightweightSession("green").use { s -> s.store(TenantedPerson(UUID.randomUUID(), "a@example.org")); s.saveChanges() }
        store.lightweightSession("blue").use { s -> s.store(TenantedPerson(UUID.randomUUID(), "a@example.org")); s.saveChanges() }
        assertThrows(DocumentAlreadyExistsException::class.java) {
            store.lightweightSession("blue").use { s -> s.store(TenantedPerson(UUID.randomUUID(), "a@example.org")); s.saveChanges() }
        }
    }

    @Test
    fun a_unique_index_over_duplicated_fields_takes_not_null_off_a_field_as_martens_does() {
        val field = fields(DfDoc::class.java) { m -> m.duplicate("name") { it.notNull() }.uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, "name") }.single()
        assertFalse(field.notNull)

        storeOptions { it.document(DfDoc::class.java) { m -> m.duplicate("name") { o -> o.index { i -> i.named("mine") } }.uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, "name") } }
        val index = configured(DfDoc::class.java).indexes.single() as IndexDefinition
        assertTrue(index.isUnique, "the index the duplicate made is the one made unique")
        assertEquals("mt_doc_dfdoc_idx_name", index.name.value, "and takes the derived name again, as Marten's AddUniqueIndex sets it")
    }

    @Test
    fun a_computed_index_over_a_duplicated_member_is_over_the_column() {
        storeOptions {
            it.document(IndexTarget::class.java) { m ->
                m.duplicate("string").index(listOf("string", "number")).uniqueIndex("string", "flag").index("string") { i -> i.casing = ComputedIndex.Casings.UPPER; i.named("upper_string") }
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals("CREATE INDEX mt_doc_indextarget_idx_stringnumber ON documents_duplicated_fields.mt_doc_indextarget USING btree ((string), (CAST(data ->> 'number' as integer)));",
            ddl(IndexTarget::class.java, "mt_doc_indextarget_idx_stringnumber"))
        assertEquals("CREATE UNIQUE INDEX mt_doc_indextarget_uidx_stringflag ON documents_duplicated_fields.mt_doc_indextarget USING btree ((string), (CAST(data ->> 'flag' as boolean)));",
            ddl(IndexTarget::class.java, "mt_doc_indextarget_uidx_stringflag"))
        assertEquals("CREATE INDEX upper_string ON documents_duplicated_fields.mt_doc_indextarget USING btree (upper(string));", ddl(IndexTarget::class.java, "upper_string"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_shapes_marten_builds_broken_are_refused_when_the_store_is_built() {
        fun refused(configure: Consumer<StoreOptions.Builder>): String =
            assertThrows(InvalidDocumentException::class.java) { storeOptions(false, configure) }.message!!

        // a second column named id
        val id = refused { it.document(DfDoc::class.java) { m -> m.duplicate("id") } }
        assertTrue(id.contains("'id'") && id.contains("a column of that name already"), id)

        // two indexes of one name, in either order
        val indexFirst = refused { it.document(DfDoc::class.java) { m -> m.index("name").duplicate("name") } }
        assertTrue(indexFirst.contains("already has an index named 'mt_doc_dfdoc_idx_name'"), indexFirst)
        val duplicateFirst = refused { it.document(DfDoc::class.java) { m -> m.duplicate("name").index("name") } }
        assertTrue(duplicateFirst.contains("already has an index named 'mt_doc_dfdoc_idx_name'"), duplicateFirst)

        // a byte[]
        val bytes = refused { it.document(ByteHolder::class.java) { m -> m.duplicate("payload") } }
        assertTrue(bytes.contains("Base64"), bytes)

        // a GIN index on a nested member that is duplicated
        val gin = refused { it.document(DfKinds::class.java) { m -> m.duplicate("inner.name").ginIndexJsonDataMember("inner.name") } }
        assertTrue(gin.contains("data -> 'inner' -> 'innername'"), gin)
        // not when the member is at the top, where Marten's path is the member's own
        storeOptions { it.document(DfKinds::class.java) { m -> m.duplicate("string").ginIndexJsonDataMember("string") } }
        assertTrue(configured(DfKinds::class.java).hasIndex("mt_doc_dfkinds_idx_string_gin"))
    }

    @Test
    fun a_member_that_cannot_be_a_column_is_refused_by_name() {
        fun refused(path: String): String = assertThrows(InvalidDocumentException::class.java) { fields(DfKinds::class.java) { m -> m.duplicate(path) } }.message!!

        assertTrue(refused("inner").contains("cannot have a duplicated field on 'inner'"), refused("inner"))
        assertTrue(refused("nope").contains("'nope'"), refused("nope"))
        val objects = assertThrows(InvalidDocumentException::class.java) { fields(SomeModel::class.java) { m -> m.duplicate("childCollection") } }.message!!
        assertTrue(objects.contains("childCollection"), objects)
        val uri = assertThrows(InvalidDocumentException::class.java) { fields(ProjectionModel::class.java) { m -> m.duplicate("uris") } }.message!!
        assertTrue(uri.contains("uris"), uri)
    }

    @Test
    fun a_column_type_the_store_cannot_copy_is_written_by_a_session_and_refused_by_a_bulk_insert() {
        execute("create extension if not exists citext")
        storeOptions { it.document(DfDoc::class.java) { m -> m.duplicate("name") { o -> o.pgType("citext") } } }
        val doc = DfDoc(UUID.randomUUID(), "MiXed")
        session.store(doc)
        session.saveChanges()
        assertEquals(listOf(doc.id.toString()), rows("select id::text from documents_duplicated_fields.mt_doc_dfdoc where name = 'mixed'"))

        val refused = assertThrows(IllegalArgumentException::class.java) { store.bulkInsert(listOf(DfDoc(UUID.randomUUID(), "x"))) }
        assertTrue(refused.message!!.contains("citext") && refused.message!!.contains("bulk insert"), refused.message)
        assertEquals(1, rows("select id::text from documents_duplicated_fields.mt_doc_dfdoc").size, "nothing of the bulk insert is left")
    }

    @Test
    fun a_value_the_column_type_cannot_hold_is_refused_by_name_and_never_shown() {
        storeOptions { it.document(DfDoc::class.java) { m -> m.duplicate("name") { o -> o.pgType("integer") } } }
        val refused = assertThrows(IllegalArgumentException::class.java) {
            session.store(DfDoc(UUID.randomUUID(), "a secret"))
            session.saveChanges()
        }
        assertTrue(refused.message!!.contains("DfDoc.name") && refused.message!!.contains("integer"), refused.message)
        assertFalse(refused.message!!.contains("a secret"))
    }

    @Test
    fun a_not_null_column_refuses_a_document_without_the_value() {
        storeOptions { it.document(DfNullableDoc::class.java) { m -> m.duplicate("optionalName") { o -> o.notNull() } } }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals("character varying not null", columns(DfNullableDoc::class.java)["optional_name"])

        val failure = assertThrows(Exception::class.java) {
            session.store(DfNullableDoc(UUID.randomUUID(), null))
            session.saveChanges()
        }
        assertEquals("23502", generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().first().sqlState)
    }

    @Test
    fun the_duplicated_columns_sit_between_the_revision_and_the_hierarchy_columns() {
        storeOptions {
            it.document(Smurf::class.java) { m -> m.addSubClass(PapaSmurf::class.java).softDeleted().useNumericRevisions(true).duplicate("ability") }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals(listOf("id", "data", "mt_last_modified", "mt_dotnet_type", "mt_version", "ability", "mt_doc_type", "mt_deleted", "mt_deleted_at"),
            columns(Smurf::class.java).keys.toList())
        assertEquals(listOf("mt_doc_smurf_idx_mt_doc_type", "mt_doc_smurf_idx_mt_deleted", "mt_doc_smurf_idx_ability"), configured(Smurf::class.java).indexes.map { it.name.value })
    }

    @Test
    fun a_duplicated_field_on_a_conjoined_table_is_filled_per_tenant() {
        storeOptions { it.document(DfDoc::class.java) { m -> m.multiTenanted().duplicate("name") } }
        val id = UUID.randomUUID()
        store.lightweightSession("green").use { s -> s.store(DfDoc(id, "green one")); s.saveChanges() }
        store.lightweightSession("blue").use { s -> s.store(DfDoc(id, "blue one")); s.saveChanges() }
        store.bulkInsert("red", listOf(DfDoc(id, "red one")))
        store.lightweightSession("blue").use { s -> s.patch<DfDoc>(id).set("name", "blue two"); s.saveChanges() }

        assertEquals(listOf("blue|blue two", "green|green one", "red|red one"), rows("select tenant_id || '|' || name from documents_duplicated_fields.mt_doc_dfdoc order by tenant_id"))
    }

    // ============================================================ Marten: DocumentDbTests/Writing/bulk_loading.cs, deferred by #40

    @Test
    fun load_with_small_batch_and_duplicated_data_field() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.duplicate("date") } }
        val data = targetsOf(100)

        store.bulkInsert(data)

        assertEquals(listOf<String?>("100"), rows("select count(*)::text from documents_duplicated_fields.mt_doc_indextarget"))
        assertEquals(listOf<String?>("1"), rows("select count(*)::text from documents_duplicated_fields.mt_doc_indextarget where date = ?",
            LocalDateTime.ofInstant(data[0].date, java.time.ZoneOffset.UTC)))
    }

    @Test
    fun load_with_small_batch_and_duplicated_fields() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.duplicate("string") } }
        val data = targetsOf(100)

        store.bulkInsert(data)

        assertEquals(listOf<String?>("100"), rows("select count(*)::text from documents_duplicated_fields.mt_doc_indextarget"))
        assertTrue(rows("select count(*)::text from documents_duplicated_fields.mt_doc_indextarget where string = ?", data[0].string).single()!!.toInt() >= 1)
    }

    /** `Bug_382_bulk_insert_that_causes_multiple_batches`, with its duplicated field; `DocumentBulkInsertTests` has it without one. */
    @Test
    fun load_with_batch_larger_than_batch_size_and_overwrite_existing_on_empty_database() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.duplicate("date") } }
        val data = targetsOf(11)

        store.bulkInsert(data, BulkInsertMode.OVERWRITE_EXISTING, 10)

        assertEquals(listOf<String?>("11"), rows("select count(*)::text from documents_duplicated_fields.mt_doc_indextarget where date is not null"))
    }

    // ============================================================ Marten: DocumentDbTests/Indexes/unique_indexes.cs

    @Test
    fun example_using_a_single_property_duplicate_field_unique_index() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, "userName") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals("CREATE UNIQUE INDEX mt_doc_indexuser_idx_user_name ON documents_duplicated_fields.mt_doc_indexuser USING btree (user_name);",
            ddl(IndexUser::class.java, "mt_doc_indexuser_idx_user_name"))
        assertEquals("character varying", columns(IndexUser::class.java)["user_name"])
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun example_using_a_multiple_properties_duplicate_field_unique_index() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, "firstName", "fullName") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals("CREATE UNIQUE INDEX mt_doc_indexuser_idx_first_name_full_name ON documents_duplicated_fields.mt_doc_indexuser USING btree (first_name, full_name);",
            ddl(IndexUser::class.java, "mt_doc_indexuser_idx_first_name_full_name"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** Marten's sample is over duplicated fields; `DocumentIndexTests` has the computed index of the same sample under this name. */
    @Test
    fun example_using_a_per_tenant_scoped_unique_index() {
        storeOptions {
            it.document(IndexUser::class.java) { m ->
                m.multiTenanted().uniqueIndexNamed("index_name", UniqueIndexType.DUPLICATED_FIELD, TenancyScope.PER_TENANT, "firstName", "lastName")
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals("CREATE UNIQUE INDEX index_name ON documents_duplicated_fields.mt_doc_indexuser USING btree (first_name, last_name, tenant_id);",
            ddl(IndexUser::class.java, "index_name"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // ============================================================ Marten: DocumentDbTests/Indexes/UniqueIndexTests.cs

    @Test
    fun given_two_documents_with_the_same_value_for_unique_field_with_single_property_when_created_then_throws_exception() {
        storeOptions { it.registerDocumentType(UniqueUserWithEmail::class.java) }
        val email = "john.smith@mail.com"

        session.store(UniqueUserWithEmail(UUID.randomUUID(), null, email, "John", "Smith"), UniqueUserWithEmail(UUID.randomUUID(), null, email, "John", "Doe"))
        val ex = assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }

        assertEquals("23505", generateSequence<Throwable>(ex) { it.cause }.filterIsInstance<SQLException>().first().sqlState)
        assertEquals(UniqueUserWithEmail::class.java, ex.documentType)
        assertTrue(ex.message!!.contains("mt_doc_uniqueuserwithemail_idx_email"), ex.message)
        assertEquals(emptyList<String?>(), rows("select email from documents_duplicated_fields.mt_doc_uniqueuserwithemail"))
    }

    // ============================================= Marten: DocumentDbTests/MultiTenancy/UniqueIndexMultiTenantTests.cs

    @Test
    fun given_two_documents_with_the_same_value_for_unique_field_with_single_property_for_different_tenants_succeeds_using_duplicated_field() {
        storeOptions {
            it.document(UniqueProject::class.java) { m ->
                m.multiTenanted().alias("ProjectUsingDuplicateField")
                    .uniqueIndexNamed("ix_duplicate_field", UniqueIndexType.DUPLICATED_FIELD, TenancyScope.PER_TENANT, "name")
            }
        }
        fun add(tenant: String?) = (if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)).use { s ->
            s.store(UniqueProject(name = "Project A"))
            s.saveChanges()
        }

        // the default tenant's unique constraint still works
        add(null)
        assertThrows(DocumentAlreadyExistsException::class.java) { add(null) }
        // but tenant abc can add a project with the same name
        add("abc")
        // as can tenant def, but only once within the tenant
        add("def")
        assertThrows(DocumentAlreadyExistsException::class.java) { add("def") }

        assertEquals(listOf("*DEFAULT*|Project A", "abc|Project A", "def|Project A"),
            rows("select tenant_id || '|' || name from documents_duplicated_fields.mt_doc_projectusingduplicatefield order by tenant_id collate \"C\""))
    }

    // ============================================================ Marten: the bug tests on indexes over duplicated fields

    /**
     * `Bug_3430_warn_when_indexes_are_too_big`, both tests (`get_useful_warning_from_apply_all_changes`,
     * `get_useful_warning_from_ensure_storage_exists`): Marten fails the migration with
     * `PostgresqlIdentifierTooLongException`; the JVM refuses the name when the store is built, so there is one test.
     */
    @Test
    fun get_useful_warning_from_apply_all_changes() {
        val indexName = "testmodel_rm_index_" + "long_".repeat(26) + "l"
        val ex = assertThrows(RuntimeException::class.java) {
            storeOptions {
                it.document(TestDocumentModel::class.java) { m -> m.uniqueIndexNamed(indexName, UniqueIndexType.DUPLICATED_FIELD, "propOne", "propTwo", "timestamp") }
            }.storage.applyAllConfiguredChangesToDatabase()
        }
        val said = generateSequence<Throwable>(ex) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        assertTrue(said.contains(indexName) && said.contains("63"), said)
    }

    /** `Bug_1018_multi_key_unique_index_schema_update_assert_failure`. */
    @Test
    fun check_database_matches_configuration_with_multi_key_unique_index() {
        storeOptions {
            it.autoCreate(AutoCreate.CREATE_OR_UPDATE)
                .document(Doc1018::class.java) { m -> m.duplicate("field1").duplicate("field2").uniqueIndex(UniqueIndexType.DUPLICATED_FIELD, "field1", "field2") }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()

        // Marten's alias starts a word at a digit that follows a lower-case letter: Field1 is field_1
        assertEquals(listOf("mt_doc_doc1018_idx_field_1", "mt_doc_doc1018_idx_field_1_field_2", "mt_doc_doc1018_idx_field_2"),
            configured(Doc1018::class.java).indexes.map { it.name.value }.sorted())
        assertEquals("CREATE UNIQUE INDEX mt_doc_doc1018_idx_field_1_field_2 ON documents_duplicated_fields.mt_doc_doc1018 USING btree (field_1, field_2);",
            ddl(Doc1018::class.java, "mt_doc_doc1018_idx_field_1_field_2"))
    }

    /**
     * `Bug_237_duplicate_indexing_Tests.save`: a member that is duplicated and then made a foreign key has one column
     * and one index, and a document is stored.
     */
    @Test
    fun save() {
        storeOptions { it.document(Bug237Issue::class.java) { m -> m.duplicate("assigneeId").foreignKey("assigneeId", Bug237User::class.java) } }

        store.lightweightSession().use { s ->
            s.store(Bug237Issue())
            s.saveChanges()
        }

        val table = configured(Bug237Issue::class.java)
        assertEquals(listOf("mt_doc_bug237issue_idx_assignee_id"), table.indexes.map { it.name.value })
        assertEquals(1, table.columns.count { it.name == "assignee_id" })
        assertEquals(listOf("mt_doc_bug237issue_assignee_id_fkey"), table.foreignKeys.map { it.name.value })
    }

    /** `Bug_1982_custom_index_with_include`: an index of the database's own, with an INCLUDE clause, does not stop the next migration. */
    @Test
    fun can_migrate_table_with_index_include_clause_from_v3_to_v4() {
        storeOptions { it.document(Bug1982TestDoc::class.java) { m -> m.duplicate("firstColumn").duplicate("secondColumn") } }
        store.storage.applyAllConfiguredChangesToDatabase(AutoCreate.CREATE_OR_UPDATE)

        execute("CREATE INDEX idx_custom_with_include_clause ON documents_duplicated_fields.mt_doc_bug1982testdoc USING btree (first_column) INCLUDE (second_column)")

        store.storage.applyAllConfiguredChangesToDatabase(AutoCreate.CREATE_OR_UPDATE)
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** `Bug_772_index_wrapping_column_does_not_match_DDL`, the control. */
    @Test
    fun index_with_no_expression_should_match_DDL() {
        storeOptions { it.document(DfCompany::class.java) { m -> m.duplicate("name") } }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun index_with_expression_not_wrapping_column_should_match_DDL() {
        storeOptions { it.document(DfCompany::class.java) { m -> m.duplicate("name") { o -> o.pgType("jsonb").index { i -> i.toGinWithJsonbPathOps() } } } }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()

        assertEquals("jsonb", columns(DfCompany::class.java)["name"])
        assertEquals("CREATE INDEX mt_doc_dfcompany_idx_name ON documents_duplicated_fields.mt_doc_dfcompany USING gin (name jsonb_path_ops);",
            ddl(DfCompany::class.java, "mt_doc_dfcompany_idx_name"))
    }

    @Test
    fun index_with_expression_wrapping_column_should_match_DDL_if_DDL_not_reformatted() {
        storeOptions {
            it.document(DfCompany::class.java) { m ->
                m.duplicate("name") { o ->
                    o.index { i ->
                        i.mask = "lower(?)"
                        i.named(i.name.value + "_lower")
                    }
                }
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()

        assertEquals("CREATE INDEX mt_doc_dfcompany_idx_name_lower ON documents_duplicated_fields.mt_doc_dfcompany USING btree (lower(name));",
            ddl(DfCompany::class.java, "mt_doc_dfcompany_idx_name_lower"))
    }

    /** `Bug_3499_duplicate_indexes_recreated_on_startup`. */
    @Test
    fun index_keeps_getting_recreated() {
        val configure = Consumer<StoreOptions.Builder> {
            it.document(TestDocumentModel::class.java) { m -> m.uniqueIndexNamed("testmodel_rm_index", UniqueIndexType.DUPLICATED_FIELD, "propOne", "propTwo", "timestamp") }
        }
        storeOptions(configure)
        store.storage.applyAllConfiguredChangesToDatabase()

        val store2 = separateStore(configure)
        store2.storage.assertDatabaseMatchesConfiguration()
        assertEquals(mapOf("prop_one" to "character varying", "prop_two" to "character varying", "timestamp" to "timestamp with time zone"),
            columns(TestDocumentModel::class.java).filterKeys { it in setOf("prop_one", "prop_two", "timestamp") })
    }

    /** `Bug_PR_2277_upsert_deleted_with_unique_key`: a delete and a store of the same unique value, in one save. */
    @Test
    fun can_upsert_deleted_record_with_unique_key() {
        storeOptions {
            it.document(RecordA::class.java) { m -> m.duplicate("uniqueKey") { o -> o.index { i -> i.isUnique = true } } }.registerDocumentType(RecordB::class.java)
        }
        val recordA = RecordA(UUID.randomUUID(), "test123")
        val recordB = RecordB(UUID.randomUUID(), "test123")
        store.bulkInsert(listOf(recordA))
        store.bulkInsert(listOf(recordB))

        session.delete(recordA)
        session.delete(recordB)
        val next = RecordA(UUID.randomUUID(), "test123")
        session.store(next)
        session.store(RecordB(UUID.randomUUID(), "test123"))
        session.saveChanges()

        assertEquals(listOf<String?>(next.id.toString() + "|test123"), rows("select id::text || '|' || unique_key from documents_duplicated_fields.mt_doc_recorda"))
    }
}

/** Marten's `UniqueUser` of `UniqueIndexTests.cs`, whole: the unique index on the email is over a duplicated field, the one on the name computed. */
internal class UniqueUserWithEmail(
    var id: UUID = EMPTY,
    var userName: String? = null,
    @UniqueIndex(indexType = UniqueIndexType.DUPLICATED_FIELD) var email: String? = null,
    @UniqueIndex(indexName = "fullname") var firstName: String? = null,
    @UniqueIndex(indexName = "fullname") var surname: String? = null,
)

/** Marten's `TestDocumentModel` (Bug_3430, Bug_3499), whose id is made of its members; here it is a member of its own. */
internal class TestDocumentModel(var id: String = "", var timestamp: OffsetDateTime? = null, var propOne: String? = null, var propTwo: String? = null)

internal class Doc1018(var id: UUID = EMPTY, var field1: String? = null, var field2: String? = null)
internal class Bug1982TestDoc(var id: UUID = EMPTY, var firstColumn: String? = null, var secondColumn: String? = null)
internal class DfCompany(var id: UUID = EMPTY, var name: String? = null)
internal class RecordA(var id: UUID = EMPTY, var uniqueKey: String? = null)
internal class RecordB(var id: UUID = EMPTY, var uniqueKey: String? = null)

internal class DfLocalTimes(var id: UUID = EMPTY, var times: MutableList<LocalDateTime>? = null)
internal class ByteHolder(var id: UUID = EMPTY, var payload: ByteArray? = null)
