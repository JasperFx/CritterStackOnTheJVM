package net.jasperfx.marten.documents

import com.fasterxml.jackson.annotation.JsonProperty
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.marten.ComputedIndex
import net.jasperfx.marten.DocumentIndex
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.EnumStorage
import net.jasperfx.marten.GinIndexed
import net.jasperfx.marten.IndexedCreatedAt
import net.jasperfx.marten.IndexedLastModified
import net.jasperfx.marten.IndexedTenantId
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.MultiTenanted
import net.jasperfx.marten.TenancyScope
import net.jasperfx.marten.UniqueIndex
import net.jasperfx.marten.query
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.IndexMethod
import net.jasperfx.weasel.tables.SortOrder
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.URI
import java.sql.SQLException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.Optional
import java.util.UUID

private val NO_ID = UUID(0L, 0L)

internal enum class IndexColor { RED, GREEN, BLUE }

/** Marten's test `Target`, cut to the members its index tests read. */
internal class IndexTarget(
    var id: UUID = NO_ID,
    var number: Int = 0,
    var userId: UUID = NO_ID,
    var flag: Boolean = false,
    var string: String = "",
    var stringField: String = "",
    var color: IndexColor = IndexColor.RED,
    var inner: IndexTarget? = null,
    var stringList: MutableList<String> = ArrayList(),
    var date: Instant = Instant.EPOCH,
    var optionalDate: Optional<Instant> = Optional.empty(),
    var optionalDateOnly: Optional<LocalDate> = Optional.empty(),
    var optionalTimeOnly: Optional<LocalTime> = Optional.empty(),
    var optionalDateTimeOffset: Optional<OffsetDateTime> = Optional.empty(),
)

/** Marten's test `User`. */
internal class IndexUser(var id: UUID = NO_ID, var userName: String = "", var firstName: String = "", var lastName: String = "", var fullName: String = "")

/** Marten's `ApiResponseRecord`. */
internal class ApiResponseRecord(var id: UUID = NO_ID, var request: String = "", var response: String = "", var requestTimeUtc: Instant = Instant.EPOCH)

/** Marten's `Bug4253Doc`: the member is stored under another name. */
internal class Bug4253Doc(var id: UUID = NO_ID, @get:JsonProperty("ts") @param:JsonProperty("ts") var timestamp: OffsetDateTime = OffsetDateTime.MIN)

/** Marten's `IndexedOrder`. */
internal class IndexedOrder(var id: UUID = NO_ID, var customerEmail: String = "")

/** Marten's `GinOrder`, `GinOrderLine` and `GinCustomer`. */
internal class GinOrder(var id: UUID = NO_ID, var lines: MutableList<GinOrderLine> = ArrayList(), var customer: GinCustomer = GinCustomer())
internal class GinOrderLine(var itemName: String = "")
internal class GinCustomer(var addresses: MutableList<String> = ArrayList())

/** Marten's `unique_indexes.Account` and `Address`. */
internal class UniqueAccount(var id: UUID = NO_ID, @UniqueIndex var number: String = "")
internal class UniqueAddress(
    var id: UUID = NO_ID,
    @UniqueIndex(indexName = "sample_uidx_person") var street: String = "",
    @UniqueIndex(indexName = "sample_uidx_person") var number: String = "",
)

/** Marten's `UniqueUser`, without the member its duplicated field is on (#42's second push). */
internal class UniqueUser(
    var id: UUID = NO_ID,
    var userName: String = "",
    @UniqueIndex(indexName = "fullname") var firstName: String = "",
    @UniqueIndex(indexName = "fullname") var surname: String = "",
)

/** Marten's `UniqueIndexMultiTenantTests.Project` and `UniqueCodePerTenant`. */
internal class UniqueProject(var id: UUID = UUID.randomUUID(), var name: String = "")
internal class UniqueCodePerTenant(
    var id: UUID = UUID.randomUUID(),
    @UniqueIndex(tenancyScope = TenancyScope.PER_TENANT, indexName = "ScopedPerTenant") var code: String = "",
)

@IndexedCreatedAt
internal class Bug6187AttributeIndexedDoc(var id: UUID = NO_ID)
internal class Bug6187FluentIndexedDoc(var id: UUID = NO_ID)

internal class DateHolder(var id: UUID = NO_ID, var date: LocalDate = LocalDate.EPOCH)
internal class TimeHolder(var id: UUID = NO_ID, var time: LocalTime = LocalTime.MIDNIGHT)
internal class ProjectionModel(var id: UUID = NO_ID, var uris: MutableList<URI> = ArrayList())
internal class Company3266(var id: UUID = NO_ID, var someDecimal: BigDecimal = BigDecimal.ZERO)
internal class Bug1822Document(var id: UUID = NO_ID, var firstName: String = "", var lastName: String = "")
internal class Photo(var id: UUID = NO_ID, var originalId: String? = null, var model: String = "", var date: OffsetDateTime = OffsetDateTime.MIN, var url: String = "")
internal class DocWithObjectArray(var id: UUID = NO_ID, var items: Array<Any?> = emptyArray())
internal class SomeModel(var id: UUID = NO_ID, var childCollection: MutableList<ChildModel> = ArrayList())
internal class ChildModel(var name: String = UUID.randomUUID().toString(), var number: Int = 0)
internal class LongEnoughNameToCauseIdTruncation(var id: UUID = NO_ID, var whyWouldYouNameSomethingThisLong: UUID = NO_ID, var shortEnough: UUID = NO_ID)
internal class Important(var id: UUID = NO_ID, var field1: String = "", var field2: String = "")
internal class LongDocumentTypeNameForPrimaryKeyConstraintTruncatiAlpha(var id: UUID = NO_ID, var name: String = "")
internal class LongDocumentTypeNameForPrimaryKeyConstraintTruncatiBetaa(var id: UUID = NO_ID, var name: String = "")
internal enum class Bug1061Enum { ONE }
internal class Bug1061Class(var id: String = "", var enum: Bug1061Enum = Bug1061Enum.ONE)
internal class Bug1821Document(var id: UUID = NO_ID, var name: String = "", var parentId: UUID? = null)

@GinIndexed
@IndexedLastModified
@IndexedTenantId
@MultiTenanted
internal class AnnotatedIndexes(var id: UUID = NO_ID, var name: String = "")

@IndexedTenantId
internal class SingleTenantWithTenantIndex(var id: UUID = NO_ID)

/**
 * Indexes on a document table (#42, `docs/marten/INDEXES.md`): computed indexes on members, unique indexes, GIN
 * indexes on the document and on a member of it, and indexes on the metadata columns.
 *
 * The first parts are Marten's tests by name, each under a comment naming its file. The JSON names are the JVM's
 * (`userId`, where Marten's DDL says `UserId`). Where Marten's test asserts through a LINQ query, the same rows are
 * read by SQL here: the query model is the query nodes'. Marten's tests that are not ported are listed, with the
 * reason, in the document.
 *
 * The rest is the JVM's own: an explicit name over the derived one, the annotations, the order of policies and the
 * mapping, the tenant-id rule, and the exception a unique index raises.
 */
class DocumentIndexTests : OneOffConfigurationsContext("documents_indexes") {
    private fun configured(type: Class<*>): Table {
        val name = store.mappingFor(type).tableName.qualifiedName
        return store.storage.allObjects().filterIsInstance<Table>().single { it.identifier.qualifiedName == name }
    }

    private fun existing(type: Class<*>): Table = TestDataSource().connection.use { configured(type).fetchExisting(it)!! }

    /**
     * The statement the store writes for [index], Marten's `ToDDL`, once [table] is seen to have the index. Read from
     * the store's own table: an index read back from the catalog is printed in weasel's comparison form (the wrapping
     * parentheses and PostgreSQL's `::text` gone), which is not what was sent.
     */
    private fun ddl(table: Table, index: String): String {
        assertTrue(table.hasIndex(index), "$index is not on ${table.identifier.qualifiedName}: ${table.indexes.map { it.name.value }}")
        val declared = store.storage.allObjects().filterIsInstance<Table>().single { it.identifier.qualifiedName == table.identifier.qualifiedName }
        return (declared.indexFor(index) as IndexDefinition).toDDL(declared)
    }

    /** The definition PostgreSQL holds for [index] in this class's schema: `pg_indexes.indexdef`. */
    private fun catalogDefinition(index: String): String? = TestDataSource().connection.use { conn ->
        conn.prepareStatement("select indexdef from pg_indexes where schemaname = 'documents_indexes' and indexname = ?").use { ps ->
            ps.setString(1, index)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun targets(count: Int): List<IndexTarget> = (1..count).map {
        IndexTarget(id = UUID.randomUUID(), number = it, userId = UUID.randomUUID(), flag = it % 2 == 0, string = "String $it", stringField = "Field $it",
            color = IndexColor.entries[it % 3], date = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(it.toLong()))
    }

    private fun sqlState(e: Throwable): String? {
        var at: Throwable? = e
        while (at != null) { if (at is SQLException) return at.sqlState; at = at.cause }
        return null
    }

    private fun rows(sql: String): List<String> = TestDataSource().connection.use { c ->
        c.createStatement().use { s ->
            s.executeQuery(sql).use { rs -> // sql-gate: SQL written in this test
                val out = ArrayList<String>()
                while (rs.next()) out.add(rs.getString(1))
                out
            }
        }
    }

    // ============================================================ Marten: DocumentDbTests/Indexes/computed_indexes.cs

    /** Marten reads through `Query<Target>().Where(x => x.Number == …)`; here the same rows are read by SQL. */
    @Test
    fun smoke_test() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.index("number") } }

        val data = targets(100)
        store.bulkInsert(data)

        assertTrue(existing(IndexTarget::class.java).hasIndex("mt_doc_indextarget_idx_number"))

        val found = session.query(IndexTarget::class.java, "where CAST(d.data ->> 'number' as integer) = ?", data.first().number)
        assertEquals(listOf(data.first().id), found.map { it!!.id })
    }

    @Test
    fun specify_a_deep_index() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.index("inner.color") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        val table = existing(IndexTarget::class.java)
        assertEquals(
            "CREATE INDEX mt_doc_indextarget_idx_inner_color ON documents_indexes.mt_doc_indextarget USING btree ((CAST(data -> 'inner' ->> 'color' as integer)));",
            ddl(table, "mt_doc_indextarget_idx_inner_color"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun specify_a_different_mechanism_to_customize_the_index() {
        storeOptions {
            it.document(IndexTarget::class.java) { m ->
                m.multiTenanted().index("number") { x ->
                    x.method = IndexMethod.BRIN
                    x.casing = ComputedIndex.Casings.LOWER
                    x.named("mt_my_name")
                    x.isConcurrent = true
                    x.isUnique = true
                    x.tenancyScope = TenancyScope.PER_TENANT
                    x.predicate = "(data ->> 'number')::integer > 10"
                }
            }
            it.document(IndexUser::class.java) { m -> m.index("lastName") { x -> x.sortOrder = SortOrder.DESC } }
        }

        val index = configured(IndexTarget::class.java).indexFor("mt_my_name") as ComputedIndex
        assertEquals(listOf("(CAST(data ->> 'number' as integer))", "tenant_id"), index.columns, "the casing is for a String member only")
        assertTrue(index.isUnique && index.isConcurrent)
        assertEquals(IndexMethod.BRIN, index.method)

        val users = configured(IndexUser::class.java)
        assertEquals("CREATE INDEX mt_doc_indexuser_idx_last_name ON documents_indexes.mt_doc_indexuser USING btree ((data ->> 'lastName') DESC);",
            ddl(users, "mt_doc_indexuser_idx_last_name"))
    }

    /** Also Marten's `create_multi_property_index_with_complex_expression`, whose anonymous-object form the JVM has no twin of. */
    @Test
    fun create_multi_property_index() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.index(listOf("userId", "flag")) } }

        store.bulkInsert(targets(100))

        val table = existing(IndexTarget::class.java)
        assertEquals(
            "CREATE INDEX mt_doc_indextarget_idx_user_idflag ON documents_indexes.mt_doc_indextarget USING btree " +
            "((CAST(data ->> 'userId' as uuid)), (CAST(data ->> 'flag' as boolean)));",
            ddl(table, "mt_doc_indextarget_idx_user_idflag"))
    }

    /** Marten's test is over F# options; the JVM's members that may hold nothing are `Optional`s, written as the value. */
    @Test
    fun fsharp_date_related_options_indexes_are_created() {
        storeOptions {
            it.document(IndexTarget::class.java) { m ->
                m.index(listOf("optionalDate", "optionalDateOnly", "optionalTimeOnly", "optionalDateTimeOffset")) { x -> x.named("mt_doc_target_idx_fsharp_date_options") }
            }
        }

        store.bulkInsert(targets(100))

        val table = existing(IndexTarget::class.java)
        assertEquals(
            "CREATE INDEX mt_doc_target_idx_fsharp_date_options ON documents_indexes.mt_doc_indextarget USING btree " +
            "((documents_indexes.mt_immutable_timestamp(data ->> 'optionalDate')), (documents_indexes.mt_immutable_date(data ->> 'optionalDateOnly')), (documents_indexes.mt_immutable_time(data ->> 'optionalTimeOnly')), (documents_indexes.mt_immutable_timestamptz(data ->> 'optionalDateTimeOffset')));",
            ddl(table, "mt_doc_target_idx_fsharp_date_options"))
    }

    @Test
    fun create_multi_property_string_index_with_casing() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.index(listOf("string", "stringField")) { c -> c.casing = ComputedIndex.Casings.UPPER } } }

        store.bulkInsert(targets(100))

        val table = existing(IndexTarget::class.java)
        assertEquals(
            "CREATE INDEX mt_doc_indextarget_idx_stringstring_field ON documents_indexes.mt_doc_indextarget USING btree (upper(data ->> 'string'), upper(data ->> 'stringField'));",
            ddl(table, "mt_doc_indextarget_idx_stringstring_field"))
    }

    @Test
    fun creating_index_using_date_should_work() {
        storeOptions { it.document(ApiResponseRecord::class.java) { m -> m.index("requestTimeUtc") }.autoCreate(AutoCreate.ALL) }
        assertEquals(SchemaPatchDifference.CREATE, store.storage.applyAllConfiguredChangesToDatabase(AutoCreate.CREATE_OR_UPDATE))

        val table = existing(ApiResponseRecord::class.java)
        assertEquals(
            "CREATE INDEX mt_doc_apiresponserecord_idx_request_time_utc ON documents_indexes.mt_doc_apiresponserecord USING btree " +
            "((documents_indexes.mt_immutable_timestamp(data ->> 'requestTimeUtc')));",
            ddl(table, "mt_doc_apiresponserecord_idx_request_time_utc"))

        val other = separateStore { it.document(ApiResponseRecord::class.java) { m -> m.index("requestTimeUtc") }.autoCreate(AutoCreate.ALL) }
        assertEquals(SchemaPatchDifference.NONE, other.storage.applyAllConfiguredChangesToDatabase(AutoCreate.CREATE_OR_UPDATE))
    }

    @Test
    fun create_index_with_custom_name() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.index("string") { x -> x.named("mt_banana_index_created_by_nigel") } } }

        val item = targets(1).first()
        item.string = "MiXeD cAsE sTrInG"
        session.store(item)
        session.saveChanges()

        assertTrue(existing(IndexTarget::class.java).hasIndex("mt_banana_index_created_by_nigel"))
    }

    @Test
    fun patch_if_missing() {
        storeOptions { it.registerDocumentType(IndexTarget::class.java) }
        store.advanced.clean.completelyRemoveAll()
        store.storage.applyAllConfiguredChangesToDatabase()

        val store2 = separateStore { it.document(IndexTarget::class.java) { m -> m.index("number") } }
        assertEquals(SchemaPatchDifference.UPDATE, store2.storage.createMigration().difference)
        store2.storage.applyAllConfiguredChangesToDatabase()
        assertTrue(existing(IndexTarget::class.java).hasIndex("mt_doc_indextarget_idx_number"))
    }

    @Test
    fun create_index_on_collection() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.index("stringList") } }

        val item = targets(1).first()
        item.stringList.add("item1")
        item.stringList.add("item2")
        session.store(item)
        session.saveChanges()

        val table = existing(IndexTarget::class.java)
        assertEquals(
            "CREATE INDEX mt_doc_indextarget_idx_string_list ON documents_indexes.mt_doc_indextarget USING btree ((CAST(data ->> 'stringList' as jsonb)));",
            ddl(table, "mt_doc_indextarget_idx_string_list"))
    }

    @Test
    fun create_multi_index_including_collection() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.index(listOf("userId", "stringList")) } }

        val item = targets(1).first()
        item.stringList.add("item1")
        item.stringList.add("item2")
        session.store(item)
        session.saveChanges()

        val table = existing(IndexTarget::class.java)
        assertEquals(
            "CREATE INDEX mt_doc_indextarget_idx_user_idstring_list ON documents_indexes.mt_doc_indextarget USING btree " +
            "((CAST(data ->> 'userId' as uuid)), (CAST(data ->> 'stringList' as jsonb)));",
            ddl(table, "mt_doc_indextarget_idx_user_idstring_list"))
    }

    /** Also Marten's `datetimeoffset_required_init_index_ddl_uses_json_property_name`: C#'s `required init` has no JVM twin. */
    @Test
    fun datetimeoffset_index_ddl_uses_json_property_name() {
        storeOptions { it.document(Bug4253Doc::class.java) { m -> m.index("timestamp") { c -> c.named("idx_b4253_ts") } }.autoCreate(AutoCreate.ALL) }
        store.storage.applyAllConfiguredChangesToDatabase(AutoCreate.CREATE_OR_UPDATE)

        val text = ddl(existing(Bug4253Doc::class.java), "idx_b4253_ts")
        assertTrue(text.contains("'ts'"), text)
        assertFalse(text.contains("'timestamp'"), text)
    }

    // ==================================================== Marten: DocumentDbTests/Indexes/computed_tenancy_indexes.cs
    // Marten's two tests partition the tables by hash as well; partitioning is not in the JVM port's plan, so these
    // run on conjoined tenancy alone.

    @Test
    fun create_index_that_includes_tenant_id() {
        storeOptions {
            it.allDocumentsAreMultiTenanted()
            it.forAllDocuments { x -> x.startIndexesByTenantId() }
            it.document(IndexUser::class.java) { m -> m.startIndexesByTenantId().index("userName") }
            it.document(IndexTarget::class.java) { m -> m.index("color") }
        }

        store.bulkInsert(targets(10))

        val table = existing(IndexTarget::class.java)
        assertEquals(
            "CREATE INDEX mt_doc_indextarget_idx_color ON documents_indexes.mt_doc_indextarget USING btree (tenant_id, (CAST(data ->> 'color' as integer)));",
            ddl(table, "mt_doc_indextarget_idx_color"))
    }

    @Test
    fun create_multi_property_index_that_includes_tenant_id() {
        storeOptions {
            it.allDocumentsAreMultiTenanted()
            it.document(IndexTarget::class.java) { m -> m.startIndexesByTenantId().index(listOf("userId", "flag")) }
        }

        store.bulkInsert(targets(10))

        val table = existing(IndexTarget::class.java)
        assertEquals(
            "CREATE INDEX mt_doc_indextarget_idx_user_idflag ON documents_indexes.mt_doc_indextarget USING btree " +
            "(tenant_id, (CAST(data ->> 'userId' as uuid)), (CAST(data ->> 'flag' as boolean)));",
            ddl(table, "mt_doc_indextarget_idx_user_idflag"))
    }

    // ============================================== Marten: DocumentDbTests/Indexes/duplicate_computed_index_names.cs
    // Marten refuses when the mapping is built (InvalidOperationException); the JVM when the store is, for a
    // registered type (InvalidDocumentException).

    @Test
    fun the_same_index_twice_throws() {
        val ex = assertThrows(InvalidDocumentException::class.java) {
            storeOptions {
                it.document(IndexedOrder::class.java) { m -> m.index("customerEmail") }
                it.document(IndexedOrder::class.java) { m -> m.index("customerEmail") }
            }
        }
        assertTrue(ex.message!!.contains(IndexedOrder::class.java.name), ex.message)
        assertTrue(ex.message!!.contains("customerEmail"), ex.message)
        assertTrue(ex.message!!.contains("mt_doc_indexedorder_idx_customer_email"), ex.message)
        assertTrue(ex.message!!.contains("named("), ex.message)
    }

    @Test
    fun a_lower_cased_index_over_an_indexed_member_throws() {
        val ex = assertThrows(InvalidDocumentException::class.java) {
            storeOptions {
                it.document(IndexedOrder::class.java) { m -> m.index("customerEmail") }
                it.document(IndexedOrder::class.java) { m -> m.index("customerEmail") { x -> x.casing = ComputedIndex.Casings.LOWER } }
            }
        }
        assertTrue(ex.message!!.contains(IndexedOrder::class.java.name), ex.message)
        assertTrue(ex.message!!.contains("customerEmail"), ex.message)
        assertTrue(ex.message!!.contains("mt_doc_indexedorder_idx_customer_email"), ex.message)
    }

    @Test
    fun two_indexes_over_one_member_with_their_own_names_both_work() {
        storeOptions {
            it.document(IndexedOrder::class.java) { m -> m.index("customerEmail") }
            it.document(IndexedOrder::class.java) { m ->
                m.index("customerEmail") { x ->
                    x.casing = ComputedIndex.Casings.LOWER
                    x.named("idx_indexedorder_customer_email_lower")
                }
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        val names = configured(IndexedOrder::class.java).indexes.filterIsInstance<ComputedIndex>().map { it.name.value }
        assertEquals(setOf("mt_doc_indexedorder_idx_customer_email", "idx_indexedorder_customer_email_lower"), names.toSet())
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // =============================================== Marten: DocumentDbTests/Indexes/gin_index_on_json_data_member.cs

    private fun ginIndexes(type: Class<*>): List<DocumentIndex> =
        configured(type).indexes.filterIsInstance<DocumentIndex>().filter { it.method == IndexMethod.GIN }

    @Test
    fun generates_expression_gin_index_ddl() {
        storeOptions { it.document(GinOrder::class.java) { m -> m.ginIndexJsonDataMember("lines") } }

        val table = configured(GinOrder::class.java)
        val text = ginIndexes(GinOrder::class.java).single().toDDL(table)
        assertTrue(text.contains("USING gin"), text)
        assertTrue(text.contains("(data -> 'lines') jsonb_path_ops"), text)
    }

    @Test
    fun database_round_trip_is_idempotent() {
        storeOptions { it.document(GinOrder::class.java) { m -> m.ginIndexJsonDataMember("lines") } }
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** Marten's query is `x.Lines.Any(l => l.ItemName == "item-3")`, which it writes as this containment. */
    @Test
    fun containment_query_uses_the_expression_index() {
        storeOptions { it.document(GinOrder::class.java) { m -> m.ginIndexJsonDataMember("lines") } }

        store.bulkInsert((0 until 100).map { GinOrder(UUID.randomUUID(), arrayListOf(GinOrderLine("item-${it % 10}"))) })

        val where = "d.data -> 'lines' @> '[{\"itemName\":\"item-3\"}]'::jsonb"
        assertEquals(10, session.query(GinOrder::class.java, "where $where").size) // sql-gate: SQL written in this test

        val plan = TestDataSource().connection.use { c ->
            c.createStatement().use { s ->
                s.execute("SET enable_seqscan = off")
                val out = ArrayList<String>()
                s.executeQuery("EXPLAIN select d.data from documents_indexes.mt_doc_ginorder as d where $where").use { rs -> // sql-gate: SQL written in this test
                    while (rs.next()) out.add(rs.getString(1))
                }
                out.joinToString("\n")
            }
        }
        assertTrue(plan.contains("_idx_lines_gin"), plan)
    }

    @Test
    fun whole_document_gin_index_after_a_member_index_keeps_both() {
        storeOptions { it.document(GinOrder::class.java) { m -> m.ginIndexJsonDataMember("lines").ginIndexJsonData() } }
        assertBothGinIndexesExist()
    }

    @Test
    fun whole_document_gin_index_before_a_member_index_keeps_both() {
        storeOptions { it.document(GinOrder::class.java) { m -> m.ginIndexJsonData().ginIndexJsonDataMember("lines") } }
        assertBothGinIndexesExist()
    }

    private fun assertBothGinIndexesExist() {
        store.storage.applyAllConfiguredChangesToDatabase()

        val table = configured(GinOrder::class.java)
        val definitions = ginIndexes(GinOrder::class.java).associate { it.name.value to it.toDDL(table) }
        assertEquals(2, definitions.size)
        assertTrue(definitions.getValue("mt_doc_ginorder_idx_data").contains("USING gin (data jsonb_path_ops)"), definitions.toString())
        assertTrue(definitions.getValue("mt_doc_ginorder_idx_lines_gin").contains("(data -> 'lines') jsonb_path_ops"), definitions.toString())

        val actual = rows("select indexdef from pg_indexes where schemaname = 'documents_indexes' and tablename = 'mt_doc_ginorder' and indexdef like '%USING gin%'")
        assertEquals(2, actual.size, actual.toString())
        assertTrue(actual.any { it.contains("_idx_data ") && it.contains("gin (data jsonb_path_ops)") }, actual.toString())
        assertTrue(actual.any { it.contains("_idx_lines_gin ") && it.contains("((data -> 'lines'::text)) jsonb_path_ops") }, actual.toString())

        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun nested_member_paths_walk_the_arrow_chain() {
        storeOptions { it.document(GinOrder::class.java) { m -> m.ginIndexJsonDataMember("customer.addresses") } }

        val text = ginIndexes(GinOrder::class.java).single().toDDL(configured(GinOrder::class.java))
        assertTrue(text.contains("(data -> 'customer' -> 'addresses') jsonb_path_ops"), text)
    }

    // ============================================================== Marten: DocumentDbTests/Indexes/unique_indexes.cs
    // The tests on a duplicated field are with #42's second push.

    @Test
    fun example_using_a_single_property_computed_unique_index() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.uniqueIndex("userName") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals("CREATE UNIQUE INDEX mt_doc_indexuser_uidx_user_name ON documents_indexes.mt_doc_indexuser USING btree ((data ->> 'userName'));",
            ddl(existing(IndexUser::class.java), "mt_doc_indexuser_uidx_user_name"))
    }

    @Test
    fun example_using_a_multiple_properties_computed_unique_index() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.uniqueIndex("firstName", "fullName") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals(
            "CREATE UNIQUE INDEX mt_doc_indexuser_uidx_first_namefull_name ON documents_indexes.mt_doc_indexuser USING btree ((data ->> 'firstName'), (data ->> 'fullName'));",
            ddl(existing(IndexUser::class.java), "mt_doc_indexuser_uidx_first_namefull_name"))
    }

    /** The computed half of Marten's test; the duplicated-field half is with the second push. */
    @Test
    fun example_using_a_per_tenant_scoped_unique_index() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.multiTenanted().uniqueIndexNamed("index_name", TenancyScope.PER_TENANT, "userName") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals("CREATE UNIQUE INDEX index_name ON documents_indexes.mt_doc_indexuser USING btree ((data ->> 'userName'), tenant_id);",
            ddl(existing(IndexUser::class.java), "index_name"))
    }

    /** Marten throws when the mapping is built; the JVM where the index is declared. The message is Marten's. */
    @Test
    fun unique_index_without_any_property_should_not_add_unique_index() {
        val ex = assertThrows(IllegalArgumentException::class.java) { storeOptions { it.document(IndexUser::class.java) { m -> m.uniqueIndex() } } }
        assertEquals("Unique index on ${IndexUser::class.java.name} requires at least one property/field", ex.message)
    }

    /** The attributes of Marten's `Account` and `Address` in that file, which its tests never store. */
    @Test
    fun the_unique_index_annotation_makes_one_index_for_each_name() {
        storeOptions { it.registerDocumentType(UniqueAccount::class.java).registerDocumentType(UniqueAddress::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()

        assertEquals("CREATE UNIQUE INDEX mt_doc_uniqueaccount_uidx_number ON documents_indexes.mt_doc_uniqueaccount USING btree ((data ->> 'number'));",
            ddl(existing(UniqueAccount::class.java), "mt_doc_uniqueaccount_uidx_number"))
        assertEquals("CREATE UNIQUE INDEX sample_uidx_person ON documents_indexes.mt_doc_uniqueaddress USING btree ((data ->> 'street'), (data ->> 'number'));",
            ddl(existing(UniqueAddress::class.java), "sample_uidx_person"))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // ============================================================= Marten: DocumentDbTests/Indexes/UniqueIndexTests.cs
    // The single-property test is over a duplicated field (the second push); the two over events need projections.

    /** Marten's test lets the save pass too; here it must be refused. Two writes to one table, so no id is named. */
    @Test
    fun given_two_documents_with_the_same_value_for_unique_field_with_multiple_properties_when_created_then_throws_exception() {
        storeOptions { it.registerDocumentType(UniqueUser::class.java) }

        session.store(UniqueUser(UUID.randomUUID(), "john.doe@gmail.com", "John", "Doe"), UniqueUser(UUID.randomUUID(), "some.mail@outlook.com", "John", "Doe"))
        val ex = assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }

        assertEquals("23505", sqlState(ex))
        assertEquals(UniqueUser::class.java, ex.documentType)
        assertNull(ex.id, "PostgreSQL names the index's key, not the row, so neither document is singled out")
        assertTrue(ex.message!!.contains("fullname"), ex.message)
    }

    // ============================================= Marten: DocumentDbTests/MultiTenancy/UniqueIndexMultiTenantTests.cs

    @Test
    fun given_two_documents_for_different_tenants_succeeds_using_attribute() {
        storeOptions { it.document(UniqueCodePerTenant::class.java) { m -> m.multiTenanted() } }

        session.store(UniqueCodePerTenant(code = "ABC"))
        session.saveChanges()

        val second = UniqueCodePerTenant(code = "ABC")
        session.store(second)
        val ex = assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
        assertEquals("23505", sqlState(ex))
        assertEquals(second.id, ex.id, "one write, so the exception names its document")
        closeSession()

        store.lightweightSession("abc").use { other ->
            other.store(UniqueCodePerTenant(code = "ABC"))
            other.saveChanges()
        }
        assertEquals("CREATE UNIQUE INDEX \"ScopedPerTenant\" ON documents_indexes.mt_doc_uniquecodepertenant USING btree ((data ->> 'code'), tenant_id);",
            ddl(existing(UniqueCodePerTenant::class.java), "ScopedPerTenant"))
    }

    @Test
    fun given_two_documents_with_the_same_value_for_unique_field_with_single_property_for_different_tenants_succeeds_using_computed_index() {
        storeOptions {
            it.document(UniqueProject::class.java) { m -> m.multiTenanted() }
            it.document(UniqueProject::class.java) { m -> m.uniqueIndexNamed("index_name", TenancyScope.PER_TENANT, "name") }
        }

        session.store(UniqueProject(name = "Project A"))
        session.saveChanges()
        session.store(UniqueProject(name = "Project A"))
        assertEquals("23505", sqlState(assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }))
        closeSession()

        store.lightweightSession("abc").use { abc ->
            abc.store(UniqueProject(name = "Project A"))
            abc.saveChanges()
        }

        store.lightweightSession("def").use { def ->
            def.store(UniqueProject(name = "Project A"))
            def.saveChanges()
            def.store(UniqueProject(name = "Project A"))
            assertEquals("23505", sqlState(assertThrows(DocumentAlreadyExistsException::class.java) { def.saveChanges() }))
        }
    }

    // ======================================== Marten: DocumentDbTests/Configuration/ignoring_indexes_on_document_table.cs

    /** Also Marten's `index_is_ignored_on_document_table`, which reaches the same table through a mapping built by hand. */
    @Test
    fun ignore_index_through_configuration() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.ignoreIndex("foo") } }

        assertEquals(listOf("foo"), store.mappingFor(IndexUser::class.java).ignoredIndexes)
        assertEquals(setOf("foo"), configured(IndexUser::class.java).ignoredIndexes)
    }

    @Test
    fun an_ignored_index_in_the_database_is_left_alone() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.ignoreIndex("foo") } }
        store.storage.applyAllConfiguredChangesToDatabase()
        TestDataSource().connection.use { c -> c.createStatement().use { it.execute("create index foo on documents_indexes.mt_doc_indexuser (mt_last_modified)") } }

        store.storage.assertDatabaseMatchesConfiguration()

        val strict = separateStore { it.registerDocumentType(IndexUser::class.java) }
        assertEquals(SchemaPatchDifference.UPDATE, strict.storage.createMigration().difference, "a store that does not ignore it would drop it")
    }

    // ============================= Marten: DocumentDbTests/Metadata/Bug_6187_created_at_index_enables_the_column.cs

    @Test
    fun the_attribute_enables_the_column_it_indexes() {
        storeOptions { it.registerDocumentType(Bug6187AttributeIndexedDoc::class.java) }

        val doc = Bug6187AttributeIndexedDoc()
        session.store(doc)
        session.saveChanges()

        assertNotNull(session.metadataFor(doc)!!.createdAt)
        val table = existing(Bug6187AttributeIndexedDoc::class.java)
        assertTrue(table.hasColumn("mt_created_at"))
        assertTrue(table.indexes.any { (it as IndexDefinition).columns.contains("mt_created_at") })
    }

    @Test
    fun the_fluent_index_enables_the_column_it_indexes() {
        storeOptions { it.document(Bug6187FluentIndexedDoc::class.java) { m -> m.indexCreatedAt() } }

        val doc = Bug6187FluentIndexedDoc()
        session.store(doc)
        session.saveChanges()

        assertNotNull(session.metadataFor(doc)!!.createdAt)
        val table = existing(Bug6187FluentIndexedDoc::class.java)
        assertTrue(table.hasColumn("mt_created_at"))
        assertTrue(table.indexes.any { (it as IndexDefinition).columns.contains("mt_created_at") })
    }

    // ================================================================ Marten: CoreTests/Bugs/Indexes (index_regressions)

    /** `Bug_2917_index_on_DateOnly.do_not_rebuild_index_for_dates`. */
    @Test
    fun do_not_rebuild_index_for_dates() {
        storeOptions { it.document(DateHolder::class.java) { m -> m.index("date") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        separateStore { it.document(DateHolder::class.java) { m -> m.index("date") } }.storage.assertDatabaseMatchesConfiguration()
    }

    /** `Bug_2917_index_on_DateOnly.do_not_rebuild_index_for_times`. */
    @Test
    fun do_not_rebuild_index_for_times() {
        storeOptions { it.document(TimeHolder::class.java) { m -> m.index("time") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        separateStore { it.document(TimeHolder::class.java) { m -> m.index("time") } }.storage.assertDatabaseMatchesConfiguration()
    }

    /** `Bug_3019_gist_gin_index_on_arrays.can_build_index`: a GIN index over a list of URIs. */
    @Test
    fun can_build_index() {
        storeOptions { it.document(ProjectionModel::class.java) { m -> m.index("uris") { q -> q.method = IndexMethod.GIN } } }

        session.store(ProjectionModel(UUID.randomUUID(), arrayListOf(URI.create("https://example.org/a"))))
        session.saveChanges()

        assertEquals("CREATE INDEX mt_doc_projectionmodel_idx_uris ON documents_indexes.mt_doc_projectionmodel USING gin ((data -> 'uris'));",
            ddl(existing(ProjectionModel::class.java), "mt_doc_projectionmodel_idx_uris"))
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** `Bug_3266_allow_for_decimal_indexes.do_not_rebuild_index`. */
    @Test
    fun do_not_rebuild_index() {
        storeOptions { it.document(Company3266::class.java) { m -> m.index("someDecimal") } }
        store.storage.applyAllConfiguredChangesToDatabase()

        separateStore { it.document(Company3266::class.java) { m -> m.index("someDecimal") } }.storage.assertDatabaseMatchesConfiguration()
    }

    // ============================================================ Marten: DocumentDbTests/Bugs/Indexes (index_regressions)

    /** `Bug_1822_recreating_index_fails_if_there_are_more_than_one_change.should_be_able_to_migrate_schema_with_multiple_schema_changes`. */
    @Test
    fun should_be_able_to_migrate_schema_with_multiple_schema_changes() {
        storeOptions {
            it.autoCreate(AutoCreate.ALL).document(Bug1822Document::class.java) { m ->
                m.index("firstName") { i -> i.casing = ComputedIndex.Casings.LOWER }.index("lastName") { i -> i.casing = ComputedIndex.Casings.LOWER }
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase(AutoCreate.ALL)

        val second = separateStore {
            it.autoCreate(AutoCreate.ALL).document(Bug1822Document::class.java) { m ->
                m.index("firstName") { i -> i.casing = ComputedIndex.Casings.UPPER }.index("lastName") { i -> i.casing = ComputedIndex.Casings.UPPER }
            }
        }
        second.storage.applyAllConfiguredChangesToDatabase(AutoCreate.ALL)

        // What the catalog holds now, in PostgreSQL's words: the second store's indexes
        assertEquals("CREATE INDEX mt_doc_bug1822document_idx_first_name ON documents_indexes.mt_doc_bug1822document USING btree (upper((data ->> 'firstName'::text)))",
            catalogDefinition("mt_doc_bug1822document_idx_first_name"))
        assertEquals("CREATE INDEX mt_doc_bug1822document_idx_last_name ON documents_indexes.mt_doc_bug1822document USING btree (upper((data ->> 'lastName'::text)))",
            catalogDefinition("mt_doc_bug1822document_idx_last_name"))
        second.storage.assertDatabaseMatchesConfiguration()
    }

    /** `Bug_2983_DateTimeOffset_index_being_erroneously_recreated.do_not_recreate_index_if_not_changed`. */
    @Test
    fun do_not_recreate_index_if_not_changed() {
        val configure = java.util.function.Consumer<net.jasperfx.marten.StoreOptions.Builder> {
            it.document(Photo::class.java) { m ->
                m.index("date") { c ->
                    c.sortOrder = SortOrder.DESC
                    c.tableSpace = "pg_default"
                }.ginIndexJsonData()
            }
        }
        storeOptions(configure)
        store.storage.applyAllConfiguredChangesToDatabase()

        // Marten's test stops here too, its assertion commented out: see a_descending_index_is_not_recreated
        val table = separateStore(configure).storage.allObjects().filterIsInstance<Table>().single { it.identifier.name.value == "mt_doc_photo" }
        assertEquals(
            "CREATE INDEX mt_doc_photo_idx_date ON documents_indexes.mt_doc_photo USING btree ((documents_indexes.mt_immutable_timestamptz(data ->> 'date')) DESC) TABLESPACE pg_default;",
            (table.indexFor("mt_doc_photo_idx_date") as IndexDefinition).toDDL(table))
    }

    /**
     * marten#2983's subject, asserted: a descending index over a `timestamptz` member is not read as changed. The
     * JVM's own test, without the `pg_default` tablespace of Marten's: weasel's comparison leaves a space where it
     * removes that clause, as Weasel's code reads, so an index that names it is read as changed.
     */
    @Test
    fun a_descending_index_is_not_recreated() {
        val configure = java.util.function.Consumer<net.jasperfx.marten.StoreOptions.Builder> {
            it.document(Photo::class.java) { m -> m.index("date") { c -> c.sortOrder = SortOrder.DESC }.ginIndexJsonData() }
        }
        storeOptions(configure)
        store.storage.applyAllConfiguredChangesToDatabase()

        separateStore(configure).storage.assertDatabaseMatchesConfiguration()
    }

    /** `Bug_3194_gist_index_on_object_array.can_create_the_index`. */
    @Test
    fun can_create_the_index() {
        storeOptions { it.document(DocWithObjectArray::class.java) { m -> m.index("items") { y -> y.toGinWithJsonbPathOps() } } }

        session.store(DocWithObjectArray(UUID.randomUUID()))
        session.saveChanges()

        assertEquals("CREATE INDEX mt_doc_docwithobjectarray_idx_items ON documents_indexes.mt_doc_docwithobjectarray USING gin ((data -> 'items') jsonb_path_ops);",
            ddl(existing(DocWithObjectArray::class.java), "mt_doc_docwithobjectarray_idx_items"))
    }

    /**
     * `Bug_3378_jsonb_ops_index_syntax.use_same_syntax_as_query`. Marten's query is
     * `x.ChildCollection.Any(c => c.Number == 1)`; here the containment it writes is read by SQL.
     */
    @Test
    fun use_same_syntax_as_query() {
        storeOptions { it.document(SomeModel::class.java) { m -> m.index("childCollection") { index -> index.toGinWithJsonbPathOps() } } }

        session.store(SomeModel(UUID.randomUUID(), arrayListOf(ChildModel(number = 1))), SomeModel(UUID.randomUUID(), arrayListOf(ChildModel(number = 2))))
        session.saveChanges()

        assertEquals(1, session.query(SomeModel::class.java, "where d.data -> 'childCollection' @> '[{\"number\":1}]'::jsonb").size)
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** `Bug_416_cannot_create_index_on_datetime_field.should_throw_a_defensive_check_telling_you_that_you_cannot_index_a_date_time_field`: it can, since `mt_immutable_timestamp`. */
    @Test
    fun should_throw_a_defensive_check_telling_you_that_you_cannot_index_a_date_time_field() {
        storeOptions { it.document(IndexTarget::class.java) { m -> m.index("date") } }
        store.storage.ensureStorageExists(IndexTarget::class.java)

        assertTrue(existing(IndexTarget::class.java).hasIndex("mt_doc_indextarget_idx_date"))
    }

    /**
     * `Bug_953_too_long_index_names.can_ensure_storage_with_index_id_greater_than_63_bytes`. Marten refuses in the
     * migration (`PostgresqlIdentifierTooLongException`); the JVM when the store is built, and a name makes it fit.
     */
    @Test
    fun can_ensure_storage_with_index_id_greater_than_63_bytes() {
        val ex = assertThrows(InvalidDocumentException::class.java) {
            storeOptions { it.document(LongEnoughNameToCauseIdTruncation::class.java) { m -> m.index("whyWouldYouNameSomethingThisLong") } }
        }
        assertTrue(ex.message!!.contains("mt_doc_longenoughnametocauseidtruncation_idx_why_would_you_name_something_this_long"), ex.message)
        assertTrue(ex.message!!.contains("named("), ex.message)

        storeOptions { it.document(LongEnoughNameToCauseIdTruncation::class.java) { m -> m.index("whyWouldYouNameSomethingThisLong") { i -> i.named("idx_long_why") } } }
        store.storage.ensureStorageExists(LongEnoughNameToCauseIdTruncation::class.java)
        assertTrue(existing(LongEnoughNameToCauseIdTruncation::class.java).hasIndex("idx_long_why"))
    }

    /** `Bug_960_drop_index_concurrently_pg_error.can_work_after_adding_a_new_index_and_dropping_an_existing_one`; the query is read by SQL. */
    @Test
    fun can_work_after_adding_a_new_index_and_dropping_an_existing_one() {
        storeOptions { it.autoCreate(AutoCreate.CREATE_OR_UPDATE).document(Important::class.java) { m -> m.index("field1") } }
        session.store(Important(UUID.randomUUID(), "field1-value", "field2.value"))
        session.saveChanges()

        val store2 = separateStore { it.autoCreate(AutoCreate.CREATE_OR_UPDATE).document(Important::class.java) { m -> m.index("field2") } }
        store2.lightweightSession().use { other ->
            assertEquals(0, other.query(Important::class.java, "where d.data ->> 'field1' = ?", "some value").size)
        }

        // `Field2` is `field_2` in Marten's table-alias form, which splits where a lower-case letter ends
        assertEquals(listOf("mt_doc_important_idx_field_2"), existing(Important::class.java).indexes.map { it.name.value })
    }

    /** `document_table_primary_key_name_length.the_primary_key_constraint_name_fits_within_the_identifier_limit`. */
    @Test
    fun the_primary_key_constraint_name_fits_within_the_identifier_limit() {
        storeOptions { it.registerDocumentType(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiAlpha::class.java) }

        val table = configured(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiAlpha::class.java)
        assertTrue("pkey_${table.identifier.name.value}_${table.primaryKeyColumns.joinToString("_")}".length > 63)
        assertTrue(table.primaryKeyName.length <= 63)
    }

    /** `document_table_primary_key_name_length.two_long_document_type_names_get_distinct_primary_key_constraint_names`. */
    @Test
    fun two_long_document_type_names_get_distinct_primary_key_constraint_names() {
        storeOptions {
            it.registerDocumentType(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiAlpha::class.java)
                .registerDocumentType(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiBetaa::class.java)
        }

        assertNotEquals(configured(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiAlpha::class.java).primaryKeyName,
            configured(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiBetaa::class.java).primaryKeyName)
    }

    /** `document_table_primary_key_name_length.both_tables_can_actually_be_created_in_one_schema`; the counts are read by SQL. */
    @Test
    fun both_tables_can_actually_be_created_in_one_schema() {
        storeOptions {
            it.registerDocumentType(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiAlpha::class.java)
                .registerDocumentType(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiBetaa::class.java)
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        session.store(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiAlpha(UUID.randomUUID(), "a"), LongDocumentTypeNameForPrimaryKeyConstraintTruncatiBetaa(UUID.randomUUID(), "b"))
        session.saveChanges()

        assertEquals(1, session.query(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiAlpha::class.java, "where true").size)
        assertEquals(1, session.query(LongDocumentTypeNameForPrimaryKeyConstraintTruncatiBetaa::class.java, "where true").size)
    }

    /** `document_table_primary_key_name_length.an_ordinary_document_type_keeps_the_name_it_always_had`. */
    @Test
    fun an_ordinary_document_type_keeps_the_name_it_always_had() {
        storeOptions { it.registerDocumentType(IndexTarget::class.java) }

        val table = configured(IndexTarget::class.java)
        assertEquals("pkey_${table.identifier.name.value}_${table.primaryKeyColumns.joinToString("_")}", table.primaryKeyName)
    }

    /**
     * `Bug_1061_string_enum_serialization_does_not_work_with_ginindexjsondata.string_enum_serialization_does_not_work_with_ginindexjsondata`.
     * Marten's test also sets the index's columns, which a `DocumentIndex` ignores; the query is read by SQL.
     */
    @Test
    fun string_enum_serialization_does_not_work_with_ginindexjsondata() {
        storeOptions { it.autoCreate(AutoCreate.CREATE_OR_UPDATE).document(Bug1061Class::class.java) { m -> m.ginIndexJsonData { i -> i.columns = listOf("to_tsvector('english', data::TEXT)") } } }
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals(listOf("data"), ginIndexes(Bug1061Class::class.java).single().columns)

        val store2 = separateStore {
            it.serialization { s -> s.enumStorage(EnumStorage.AS_STRING) }.document(Bug1061Class::class.java) { m -> m.ginIndexJsonData() }
        }
        store2.lightweightSession().use { other ->
            other.store(Bug1061Class("one", Bug1061Enum.ONE))
            other.saveChanges()
        }
        store2.lightweightSession().use { other ->
            assertEquals(1, other.query(Bug1061Class::class.java, "where d.data @> '{\"enum\":\"ONE\"}'::jsonb").size)
        }
    }

    /** `Bug_1821_schema_validation_fails_if_document_has_indexes_or_foreign_keys.schema_validation_should_succeed_when_document_has_index`. */
    @Test
    fun schema_validation_should_succeed_when_document_has_index() = validates { m -> m.index("name") }

    /** `…schema_validation_should_succeed_when_document_has_index_to_upper`. */
    @Test
    fun schema_validation_should_succeed_when_document_has_index_to_upper() = validates { m -> m.index("name") { i -> i.casing = ComputedIndex.Casings.UPPER } }

    /** `…schema_validation_should_succeed_when_document_has_index_to_lower`. */
    @Test
    fun schema_validation_should_succeed_when_document_has_index_to_lower() = validates { m -> m.index("name") { i -> i.casing = ComputedIndex.Casings.LOWER } }

    /** `…schema_validation_should_succeed_when_document_has_foreign_key`: a key from the type to itself. */
    @Test
    fun schema_validation_should_succeed_when_document_has_foreign_key() = validates { m -> m.foreignKey("parentId", Bug1821Document::class.java) }

    private fun validates(configure: java.util.function.Consumer<net.jasperfx.marten.DocumentMapping.Builder<Bug1821Document>>) {
        storeOptions { it.autoCreate(AutoCreate.ALL).document(Bug1821Document::class.java, configure) }
        store.storage.applyAllConfiguredChangesToDatabase(AutoCreate.ALL)
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // =========================================================================================== the JVM's own

    /** The lead's condition on the naming rule: a name that is given wins over the derived one, for every kind of index. */
    @Test
    fun an_explicit_index_name_overrides_the_derived_one() {
        storeOptions {
            it.document(IndexUser::class.java) { m ->
                m.multiTenanted()
                    .index("userName") { i -> i.named("by_user_name") }
                    .uniqueIndexNamed("one_full_name", "fullName")
                    .ginIndexJsonData { i -> i.named("whole_document") }
                    .ginIndexJsonDataMember("lastName") { i -> i.named("last_name_gin") }
                    .indexLastModified { i -> i.named("by_modified") }
                    .indexCreatedAt { i -> i.named("by_created") }
                    .indexTenantId { i -> i.named("by_tenant") }
                    .softDeletedWithIndex { i -> i.named("by_deleted_at") }
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        val names = existing(IndexUser::class.java).indexes.map { it.name.value }.toSet()
        assertEquals(setOf("by_user_name", "one_full_name", "whole_document", "last_name_gin", "by_modified", "by_created", "by_tenant", "by_deleted_at",
            "mt_doc_indexuser_idx_mt_deleted"), names)
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_derived_names_are_martens() {
        storeOptions {
            it.document(IndexUser::class.java) { m ->
                m.multiTenanted().index("userName").uniqueIndex("fullName").ginIndexJsonData().ginIndexJsonDataMember("lastName")
                    .indexLastModified().indexCreatedAt().indexTenantId().softDeletedWithIndex()
            }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        val names = existing(IndexUser::class.java).indexes.map { it.name.value }.toSet()
        assertEquals(setOf("mt_doc_indexuser_idx_user_name", "mt_doc_indexuser_uidx_full_name", "mt_doc_indexuser_idx_data", "mt_doc_indexuser_idx_lastname_gin",
            "mt_doc_indexuser_idx_mt_last_modified", "mt_doc_indexuser_idx_mt_created_at", "mt_doc_indexuser_idx_tenant_id", "mt_doc_indexuser_idx_mt_deleted_at",
            "mt_doc_indexuser_idx_mt_deleted"), names)
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun the_class_annotations_declare_the_indexes() {
        storeOptions { it.registerDocumentType(AnnotatedIndexes::class.java).registerDocumentType(SingleTenantWithTenantIndex::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()

        val table = existing(AnnotatedIndexes::class.java)
        assertEquals(setOf("mt_doc_annotatedindexes_idx_data", "mt_doc_annotatedindexes_idx_mt_last_modified", "mt_doc_annotatedindexes_idx_tenant_id"),
            table.indexes.map { it.name.value }.toSet())
        assertEquals("CREATE INDEX mt_doc_annotatedindexes_idx_data ON documents_indexes.mt_doc_annotatedindexes USING gin (data jsonb_path_ops);",
            ddl(table, "mt_doc_annotatedindexes_idx_data"))

        assertTrue(existing(SingleTenantWithTenantIndex::class.java).indexes.isEmpty(), "no tenant_id, so no index on it, as in Marten")
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** A metadata-column index declared by an annotation and again on the mapping is one index, the mapping's. */
    @Test
    fun a_metadata_column_index_declared_twice_is_one_index() {
        storeOptions { it.document(AnnotatedIndexes::class.java) { m -> m.indexLastModified { i -> i.sortOrder = SortOrder.DESC } } }

        val index = configured(AnnotatedIndexes::class.java).indexes.filterIsInstance<DocumentIndex>().single { it.columns == listOf("mt_last_modified") }
        assertEquals(SortOrder.DESC, index.sortOrder)
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    /** marten#6017: the whole-document index declared twice is one index, and the second declaration configures it. */
    @Test
    fun the_whole_document_gin_index_declared_twice_is_one_index() {
        storeOptions { it.document(AnnotatedIndexes::class.java) { m -> m.ginIndexJsonData { i -> i.fillFactor = 70 } } }

        val index = ginIndexes(AnnotatedIndexes::class.java).single()
        assertEquals(70, index.fillFactor)
        assertEquals("? jsonb_path_ops", index.mask)
    }

    @Test
    fun a_policy_declares_an_index_for_every_type_and_the_mapping_adds_its_own() {
        storeOptions {
            it.forAllDocuments { m -> m.indexLastModified() }
            it.document(IndexUser::class.java) { m -> m.index("userName") }
            it.registerDocumentType(IndexedOrder::class.java)
        }

        assertEquals(listOf("mt_doc_indexuser_idx_mt_last_modified", "mt_doc_indexuser_idx_user_name"), configured(IndexUser::class.java).indexes.map { it.name.value })
        assertEquals(listOf("mt_doc_indexedorder_idx_mt_last_modified"), configured(IndexedOrder::class.java).indexes.map { it.name.value })
    }

    /** marten#5812: a unique index that is global never leads with `tenant_id`; one per tenant does, and then has it once. */
    @Test
    fun a_global_unique_index_never_starts_with_the_tenant_id() {
        storeOptions {
            it.document(IndexUser::class.java) { m ->
                m.multiTenanted().startIndexesByTenantId()
                    .uniqueIndex("userName")
                    .uniqueIndex(TenancyScope.PER_TENANT, "fullName")
                    .index("lastName")
            }
        }
        val table = configured(IndexUser::class.java)

        assertEquals(listOf("(data ->> 'userName')"), (table.indexFor("mt_doc_indexuser_uidx_user_name") as IndexDefinition).columns)
        assertEquals(listOf("tenant_id", "(data ->> 'fullName')"), (table.indexFor("mt_doc_indexuser_uidx_full_name") as IndexDefinition).columns)
        assertEquals(listOf("tenant_id", "(data ->> 'lastName')"), (table.indexFor("mt_doc_indexuser_idx_last_name") as IndexDefinition).columns)

        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun a_second_unique_index_of_the_same_name_changes_nothing() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.uniqueIndexNamed("one", "userName").uniqueIndexNamed("one", "fullName") } }

        val index = configured(IndexUser::class.java).indexes.filterIsInstance<ComputedIndex>().single()
        assertEquals(listOf("userName"), index.memberPaths, "Marten's AddUniqueIndex hands back the index of that name")
    }

    @Test
    fun a_member_that_does_not_exist_fails_the_stores_construction() {
        val ex = assertThrows(InvalidDocumentException::class.java) { storeOptions { it.document(IndexUser::class.java) { m -> m.index("nickname") } } }
        assertTrue(ex.message!!.contains(IndexUser::class.java.name) && ex.message!!.contains("nickname") && ex.message!!.contains("userName"), ex.message)

        val nested = assertThrows(InvalidDocumentException::class.java) { storeOptions { it.document(IndexUser::class.java) { m -> m.uniqueIndex("userName.length") } } }
        assertTrue(nested.message!!.contains("userName"), nested.message)

        val gin = assertThrows(InvalidDocumentException::class.java) { storeOptions { it.document(GinOrder::class.java) { m -> m.ginIndexJsonDataMember("orders") } } }
        assertTrue(gin.message!!.contains("orders"), gin.message)
    }

    /** A type nobody registered gets its mapping at first use, so that is where its index is refused. */
    @Test
    fun an_unregistered_types_index_is_checked_at_first_use() {
        storeOptions { it.forAllDocuments { m -> if (m.documentType == IndexedOrder::class.java) m.index("customerEmial") } }

        val ex = assertThrows(InvalidDocumentException::class.java) { session.store(IndexedOrder(UUID.randomUUID(), "a@example.org")) }
        assertTrue(ex.message!!.contains("customerEmial"), ex.message)
    }

    @Test
    fun an_index_on_a_column_the_type_does_not_have_is_refused() {
        val ex = assertThrows(InvalidDocumentException::class.java) {
            storeOptions { it.document(IndexUser::class.java) { m -> m.metadata { d -> d.lastModified().enabled(false) }.indexLastModified() } }
        }
        assertTrue(ex.message!!.contains("mt_last_modified"), ex.message)
    }

    /** One write the index refuses names its document; the exception carries PostgreSQL's error, and no bound value is in its message. */
    @Test
    fun a_unique_index_refuses_the_write_with_the_documents_type_and_id() {
        storeOptions { it.document(IndexUser::class.java) { m -> m.uniqueIndex("userName") } }
        session.store(IndexUser(UUID.randomUUID(), "ada"))
        session.saveChanges()

        val second = IndexUser(UUID.randomUUID(), "ada")
        for (write in listOf<(IndexUser) -> Unit>({ session.store(it) }, { session.insert(it) })) {
            write(second)
            val ex = assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
            assertEquals(IndexUser::class.java, ex.documentType)
            assertEquals(second.id, ex.id)
            assertEquals("23505", sqlState(ex))
            assertEquals("Document already exists ${IndexUser::class.java.name}: ${second.id}", ex.message)
            closeSession() // a refused save keeps its operations; the next write starts on a new session
        }

        val first = session.query(IndexUser::class.java, "where d.data ->> 'userName' = ?", "ada").single()!!
        val other = IndexUser(UUID.randomUUID(), "bob")
        session.store(other)
        session.saveChanges()
        closeSession()
        other.userName = "ada"
        session.update(other)
        val ex = assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
        assertEquals(other.id, ex.id)
        assertNotEquals(first.id, ex.id)
    }
}
