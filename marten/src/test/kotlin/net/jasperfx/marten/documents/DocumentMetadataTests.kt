package net.jasperfx.marten.documents

import net.jasperfx.marten.CausationIdMetadata
import net.jasperfx.marten.CorrelationIdMetadata
import net.jasperfx.marten.CreatedAtMetadata
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.HeadersMetadata
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.LastModifiedByMetadata
import net.jasperfx.marten.LastModifiedMetadata
import net.jasperfx.marten.MetadataColumn
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.TenantIdMetadata
import net.jasperfx.marten.Version
import net.jasperfx.marten.load
import net.jasperfx.marten.storage.DocumentTables
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

private val NIL = UUID(0L, 0L)

/** The default mapping: Marten 10's three informational columns and no other. */
internal class Parcel(var id: UUID = NIL, var label: String = "")

/** Every metadata member a session fills, settable. Each annotation also puts its column in the table. */
internal class AuditedParcel(
    var id: UUID = NIL,
    var label: String = "",
    @CorrelationIdMetadata var correlationId: String? = null,
    @CausationIdMetadata var causationId: String? = null,
    @LastModifiedByMetadata var lastModifiedBy: String? = null,
    @HeadersMetadata var headers: Map<String, Any?>? = null,
    @LastModifiedMetadata var lastModified: Instant? = null,
    @CreatedAtMetadata var createdAt: OffsetDateTime? = null,
)

/** Metadata on an immutable type: every value arrives through the constructor at a load. */
internal data class StampedParcel(
    val id: UUID,
    val label: String,
    @CorrelationIdMetadata val correlationId: String? = null,
    @LastModifiedByMetadata val lastModifiedBy: String? = null,
    @LastModifiedMetadata val lastModified: Instant? = null,
    @CreatedAtMetadata val createdAt: Instant? = null,
)

/** The columns turned on in the mapping, with no member. */
internal class ColumnsOnly(var id: UUID = NIL, var label: String = "")

/** Members named in the mapping, with no annotation. */
internal class NamedMembers(var id: UUID = NIL, var trace: String? = null, var changedBy: String? = null, var changedAt: Instant? = null)

/** Conjoined tenancy, with the tenant id read into a member. */
internal class TenantParcel(var id: UUID = NIL, var label: String = "", @TenantIdMetadata var tenant: String? = null)

/** A correlation id member that does not take null. */
internal class StrictParcel(var id: UUID = NIL, @CorrelationIdMetadata var correlationId: String = "")

/** Numeric revisions, for `metadataFor`'s revision. */
internal class CountedParcel(var id: UUID = NIL, var label: String = "", @Version var revision: Long = 0)

/** No informational column at all. */
internal class BareParcel(var id: UUID = NIL, var label: String = "")

internal class WrongStamp(var id: UUID = NIL, @LastModifiedMetadata var lastModified: String? = null)
internal class WrongTrace(var id: UUID = NIL, @CorrelationIdMetadata var correlationId: UUID? = null)
internal class LonelyTenant(var id: UUID = NIL, @TenantIdMetadata var tenant: String? = null)

/**
 * Marten 10's document metadata (#37), the JVM's own tests beside `DocumentMetadataCompliance`: which columns a
 * table has, the members mapped onto them, what a write puts there and a load reads back, and `metadataFor`.
 */
class DocumentMetadataTests : StoreContext<DocumentMetadataFixture>(DocumentMetadataFixture::class.java) {
    override fun beforeTest() {
        store.advanced.clean.deleteAllDocuments()
    }

    private fun <T : Any> mapping(type: Class<T>, configure: (StoreOptions.Builder) -> Unit = {}): DocumentMapping<*> {
        val options = StoreOptions.builder(NoDatabase).also(configure).build()
        return options.documentMappings.firstOrNull { it.documentType == type } ?: options.mappingForUnregistered(type)
    }

    private fun columns(mapping: DocumentMapping<*>): List<String> = DocumentTables.columnsOf(mapping).columns.map { it.name }

    private fun cell(table: String, column: String, id: UUID): String? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select ").appendIdentifier(Identifier.of(column)).append("::text from ")
            .appendIdentifier(DbObjectName(fixture.schemaName, table)).append(" where id = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.setObject(1, id)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    private fun columnDefault(table: String, column: String): String? = TestDataSource().connection.use { conn ->
        conn.prepareStatement(
            "select data_type || ' ' || coalesce(column_default, '-') from information_schema.columns " +
                "where table_schema = ? and table_name = ? and column_name = ?",
        ).use { ps ->
            ps.setString(1, fixture.schemaName)
            ps.setString(2, table)
            ps.setString(3, column)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    /** Store [document] in a session of its own that carries the three tracking values and, when given, a header. */
    private fun saveTracked(document: Any, correlationId: String?, causationId: String?, user: String?, header: Pair<String, Any?>? = null) {
        store.lightweightSession().use { session ->
            session.correlationId = correlationId
            session.causationId = causationId
            session.lastModifiedBy = user
            if (header != null) session.setHeader(header.first, header.second)
            session.store(document)
            session.saveChanges()
        }
    }

    // ---------------------------------------------------------------- the mapping (no database)

    @Test
    fun the_default_mapping_has_marten_10s_three_informational_columns_and_no_other() {
        val parcel = mapping(Parcel::class.java)

        assertEquals(listOf("id", "data", "mt_last_modified", "mt_version", "mt_dotnet_type"), columns(parcel))
        for (column in listOf(MetadataColumn.CREATED_AT, MetadataColumn.CORRELATION_ID, MetadataColumn.CAUSATION_ID,
            MetadataColumn.LAST_MODIFIED_BY, MetadataColumn.HEADERS)) {
            assertFalse(parcel.hasMetadata(column), "${column.columnName} is opt-in in Marten 10")
        }
    }

    @Test
    fun a_member_annotation_maps_the_member_and_turns_its_column_on() {
        val audited = mapping(AuditedParcel::class.java)

        assertEquals(
            listOf("id", "data", "mt_last_modified", "mt_version", "mt_dotnet_type", "mt_created_at", "correlation_id", "causation_id",
                "last_modified_by", "headers"),
            columns(audited), "Marten's column order",
        )
        assertEquals("correlationId", audited.metadataMember(MetadataColumn.CORRELATION_ID))
        assertEquals("causationId", audited.metadataMember(MetadataColumn.CAUSATION_ID))
        assertEquals("lastModifiedBy", audited.metadataMember(MetadataColumn.LAST_MODIFIED_BY))
        assertEquals("headers", audited.metadataMember(MetadataColumn.HEADERS))
        assertEquals("lastModified", audited.metadataMember(MetadataColumn.LAST_MODIFIED))
        assertEquals("createdAt", audited.metadataMember(MetadataColumn.CREATED_AT))
    }

    @Test
    fun the_mapping_turns_a_column_on_without_a_member_and_names_a_member_without_an_annotation() {
        val columnsOnly = mapping(ColumnsOnly::class.java) {
            it.document(ColumnsOnly::class.java) { m -> m.metadata { md -> md.createdAt().enabled(true); md.headers().enabled(true) } }
        }
        assertEquals(listOf("id", "data", "mt_last_modified", "mt_version", "mt_dotnet_type", "mt_created_at", "headers"), columns(columnsOnly))
        assertNull(columnsOnly.metadataMember(MetadataColumn.CREATED_AT))

        val named = mapping(NamedMembers::class.java) {
            it.document(NamedMembers::class.java) { m ->
                m.metadata { md -> md.correlationId().mapTo("trace"); md.lastModifiedBy().mapTo("changedBy"); md.lastModified().mapTo("changedAt") }
            }
        }
        assertEquals("trace", named.metadataMember(MetadataColumn.CORRELATION_ID))
        assertTrue(named.hasMetadata(MetadataColumn.LAST_MODIFIED_BY), "naming a member turns the column on, as in Marten")
        assertEquals("changedAt", named.metadataMember(MetadataColumn.LAST_MODIFIED))
    }

    @Test
    fun the_informational_columns_can_be_switched_off_but_a_guarded_type_keeps_its_version() {
        val bare = mapping(BareParcel::class.java) {
            it.document(BareParcel::class.java) { m -> m.metadata { md -> md.disableInformationalFields() } }
        }
        assertEquals(listOf("id", "data"), columns(bare))

        val counted = mapping(CountedParcel::class.java) {
            it.document(CountedParcel::class.java) { m -> m.metadata { md -> md.disableInformationalFields() } }
        }
        assertEquals(listOf("id", "data", "mt_version"), columns(counted), "numeric revisions need the column")

        val byPolicy = mapping(Parcel::class.java) { it.disableInformationalFields() }
        assertEquals(listOf("id", "data"), columns(byPolicy), "Marten's policy DisableInformationalFields")
    }

    @Test
    fun a_member_of_the_wrong_type_or_without_what_it_needs_is_refused() {
        val wrongStamp = assertThrows(InvalidDocumentException::class.java) { mapping(WrongStamp::class.java) }
        assertTrue(wrongStamp.message!!.contains("an Instant or an OffsetDateTime"), wrongStamp.message)

        val wrongTrace = assertThrows(InvalidDocumentException::class.java) { mapping(WrongTrace::class.java) }
        assertTrue(wrongTrace.message!!.contains("a String"), wrongTrace.message)

        val lonely = assertThrows(InvalidDocumentException::class.java) { mapping(LonelyTenant::class.java) }
        assertTrue(lonely.message!!.contains("must be multi-tenanted"), lonely.message)

        val missing = assertThrows(InvalidDocumentException::class.java) {
            mapping(Parcel::class.java) { it.document(Parcel::class.java) { m -> m.metadata { md -> md.correlationId().mapTo("nope") } } }
        }
        assertTrue(missing.message!!.contains("has no member 'nope'"), missing.message)
    }

    // ---------------------------------------------------------------- the table

    @Test
    fun the_metadata_columns_have_martens_types_and_defaults() {
        assertEquals("timestamp with time zone transaction_timestamp()", columnDefault("mt_doc_auditedparcel", "mt_created_at"))
        assertEquals("timestamp with time zone transaction_timestamp()", columnDefault("mt_doc_auditedparcel", "mt_last_modified"))
        assertEquals("character varying -", columnDefault("mt_doc_auditedparcel", "correlation_id"))
        assertEquals("character varying -", columnDefault("mt_doc_auditedparcel", "causation_id"))
        assertEquals("character varying -", columnDefault("mt_doc_auditedparcel", "last_modified_by"))
        assertEquals("jsonb -", columnDefault("mt_doc_auditedparcel", "headers"))
        assertNull(columnDefault("mt_doc_parcel", "mt_created_at"), "opt-in: the default table has no such column")
        assertNull(columnDefault("mt_doc_bareparcel", "mt_version"))
    }

    // ---------------------------------------------------------------- what a write puts in the columns and on the members

    @Test
    fun a_write_puts_the_sessions_values_into_the_columns_and_onto_the_members() {
        val parcel = AuditedParcel(id = UUID.randomUUID(), label = "first", correlationId = "stale", lastModifiedBy = "stale")

        saveTracked(parcel, "trace-1", "cause-1", "alice", "region" to "eu")

        assertEquals("trace-1", cell("mt_doc_auditedparcel", "correlation_id", parcel.id))
        assertEquals("cause-1", cell("mt_doc_auditedparcel", "causation_id", parcel.id))
        assertEquals("alice", cell("mt_doc_auditedparcel", "last_modified_by", parcel.id))
        assertEquals("{\"region\": \"eu\"}", cell("mt_doc_auditedparcel", "headers", parcel.id))
        assertEquals(AuditedParcel::class.java.name, cell("mt_doc_auditedparcel", "mt_dotnet_type", parcel.id))

        // the document that was stored says the same, and so does its JSON: the session wins over what it carried
        assertEquals("trace-1", parcel.correlationId)
        assertEquals("alice", parcel.lastModifiedBy)
        assertEquals(mapOf("region" to "eu"), parcel.headers)
        val stored = store.serializer.fromJson(cell("mt_doc_auditedparcel", "data", parcel.id)!!, AuditedParcel::class.java)
        assertEquals("trace-1", stored.correlationId)
        assertEquals("alice", stored.lastModifiedBy)
    }

    @Test
    fun a_load_reads_the_columns_into_the_members() {
        val parcel = AuditedParcel(id = UUID.randomUUID(), label = "first")
        saveTracked(parcel, "trace-1", "cause-1", "alice", "region" to "eu")

        val loaded = store.querySession().use { it.load<AuditedParcel>(parcel.id) }!!

        assertEquals("trace-1", loaded.correlationId)
        assertEquals("cause-1", loaded.causationId)
        assertEquals("alice", loaded.lastModifiedBy)
        assertEquals(mapOf("region" to "eu"), loaded.headers, "the headers member has what the JSON holds, as in Marten")
        val metadata = store.querySession().use { it.metadataFor(loaded) }!!
        assertEquals(metadata.lastModified, loaded.lastModified)
        assertEquals(metadata.createdAt, loaded.createdAt!!.toInstant())
    }

    @Test
    fun each_write_restamps_and_a_session_with_no_value_clears_the_member() {
        val parcel = AuditedParcel(id = UUID.randomUUID(), label = "first")
        saveTracked(parcel, "trace-1", "cause-1", "alice", "region" to "eu")

        saveTracked(parcel, null, null, null)

        assertNull(cell("mt_doc_auditedparcel", "correlation_id", parcel.id))
        assertNull(cell("mt_doc_auditedparcel", "last_modified_by", parcel.id))
        assertNull(cell("mt_doc_auditedparcel", "headers", parcel.id), "a session with no header writes null, as in Marten")
        val loaded = store.querySession().use { it.load<AuditedParcel>(parcel.id) }!!
        assertNull(loaded.correlationId)
        assertNull(loaded.causationId)
        assertNull(loaded.lastModifiedBy)
    }

    @Test
    fun insert_and_update_write_the_same_columns_as_store() {
        val parcel = AuditedParcel(id = UUID.randomUUID(), label = "first")
        store.lightweightSession().use { session ->
            session.correlationId = "trace-insert"
            session.lastModifiedBy = "alice"
            session.insert(parcel)
            session.saveChanges()
        }
        assertEquals("trace-insert", cell("mt_doc_auditedparcel", "correlation_id", parcel.id))
        val created = store.querySession().use { it.metadataFor(parcel) }!!.createdAt

        store.lightweightSession().use { session ->
            session.correlationId = "trace-update"
            session.lastModifiedBy = "bob"
            session.setHeader("attempt", 2)
            session.update(parcel)
            session.saveChanges()
        }

        assertEquals("trace-update", cell("mt_doc_auditedparcel", "correlation_id", parcel.id))
        assertEquals("bob", cell("mt_doc_auditedparcel", "last_modified_by", parcel.id))
        assertEquals("{\"attempt\": 2}", cell("mt_doc_auditedparcel", "headers", parcel.id))
        assertEquals(created, store.querySession().use { it.metadataFor(parcel) }!!.createdAt)
    }

    @Test
    fun an_immutable_document_gets_the_columns_through_its_constructor() {
        val parcel = StampedParcel(UUID.randomUUID(), "first")

        saveTracked(parcel, "trace-1", null, "alice")

        assertNull(parcel.correlationId, "an immutable document is never changed")
        val loaded = store.querySession().use { it.load<StampedParcel>(parcel.id) }!!
        assertEquals("trace-1", loaded.correlationId)
        assertEquals("alice", loaded.lastModifiedBy)
        val metadata = store.querySession().use { it.metadataFor(loaded) }!!
        assertEquals(metadata.lastModified, loaded.lastModified)
        assertEquals(metadata.createdAt, loaded.createdAt)
        assertEquals("first", loaded.label)
    }

    @Test
    fun members_named_in_the_mapping_are_filled_like_annotated_ones() {
        val document = NamedMembers(id = UUID.randomUUID())

        saveTracked(document, "trace-9", null, "carol")

        val loaded = store.querySession().use { it.load<NamedMembers>(document.id) }!!
        assertEquals("trace-9", loaded.trace)
        assertEquals("carol", loaded.changedBy)
        assertNotNull(loaded.changedAt)
    }

    @Test
    fun a_member_that_does_not_take_null_says_so_when_the_session_has_no_value() {
        val strict = StrictParcel(id = UUID.randomUUID())

        val refused = assertThrows(InvalidDocumentException::class.java) { saveTracked(strict, null, null, null) }

        assertTrue(refused.message!!.contains("does not take null"), refused.message)
        saveTracked(strict, "trace-1", null, null)
        assertEquals("trace-1", store.querySession().use { it.load<StrictParcel>(strict.id) }!!.correlationId)
    }

    @Test
    fun the_tenant_id_is_read_into_its_member() {
        val parcel = TenantParcel(id = UUID.randomUUID(), label = "red's")
        store.lightweightSession("red").use { it.store(parcel); it.saveChanges() }

        val loaded = store.querySession("red").use { it.load<TenantParcel>(parcel.id) }!!

        assertEquals("red", loaded.tenant)
        assertNull(store.querySession("blue").use { it.load<TenantParcel>(parcel.id) })
    }

    @Test
    fun a_table_without_informational_columns_still_stores_and_loads() {
        val bare = BareParcel(id = UUID.randomUUID(), label = "plain")

        store.lightweightSession().use { it.store(bare); it.saveChanges() }
        store.lightweightSession().use { bare.label = "changed"; it.update(bare); it.saveChanges() }

        assertEquals("changed", store.querySession().use { it.load<BareParcel>(bare.id) }!!.label)
        val metadata = store.querySession().use { it.metadataFor(bare) }!!
        assertNull(metadata.currentVersion)
        assertNull(metadata.lastModified)
        assertNull(metadata.dotNetType)
    }

    // ---------------------------------------------------------------- metadataFor

    @Test
    fun metadata_for_reads_the_row_in_one_round_trip() {
        val parcel = AuditedParcel(id = UUID.randomUUID(), label = "first")
        saveTracked(parcel, "trace-1", "cause-1", "alice", "region" to "eu")

        store.querySession().use { query ->
            var metadata: net.jasperfx.marten.DocumentMetadata? = null
            assertEquals(1, WireCounter.roundTripsOf { metadata = query.metadataFor(parcel) })
            val read = metadata!!
            assertEquals(parcel.id, read.id)
            assertNotNull(read.currentVersion)
            assertEquals(0L, read.currentRevision)
            assertNotNull(read.lastModified)
            assertNotNull(read.createdAt)
            assertEquals(AuditedParcel::class.java.name, read.dotNetType)
            assertEquals("trace-1", read.correlationId)
            assertEquals("cause-1", read.causationId)
            assertEquals("alice", read.lastModifiedBy)
            assertEquals(mapOf("region" to "eu"), read.headers)
            assertFalse(read.deleted)
            assertNull(read.deletedAt)
            assertNull(read.documentType, "not a hierarchy")
            assertNull(read.tenantId, "not multi-tenanted")
        }
    }

    @Test
    fun metadata_for_a_document_that_is_not_stored_is_null() {
        assertNull(store.querySession().use { it.metadataFor(Parcel(id = UUID.randomUUID())) })
    }

    @Test
    fun metadata_for_the_default_mapping_has_no_opt_in_values() {
        val parcel = Parcel(id = UUID.randomUUID(), label = "plain")
        saveTracked(parcel, "trace-1", "cause-1", "alice", "region" to "eu")

        val metadata = store.querySession().use { it.metadataFor(parcel) }!!

        assertNotNull(metadata.currentVersion)
        assertNotNull(metadata.lastModified)
        assertNull(metadata.createdAt)
        assertNull(metadata.correlationId)
        assertNull(metadata.lastModifiedBy)
        assertTrue(metadata.headers.isEmpty())
    }

    // DocumentMetadataCompliance.created_does_not_move_on_an_update and last_modified_moves_forward_on_an_update read
    // through IDocumentStoreDiagnostics (the ledger defers them to diagnostics-explorer); this is what they assert
    @Test
    fun created_does_not_move_on_an_update_and_last_modified_moves_forward() {
        val parcel = AuditedParcel(id = UUID.randomUUID(), label = "first")
        saveTracked(parcel, null, null, null)
        val first = store.querySession().use { it.metadataFor(parcel) }!!

        parcel.label = "second"
        saveTracked(parcel, null, null, null)
        val second = store.querySession().use { it.metadataFor(parcel) }!!

        assertEquals(first.createdAt, second.createdAt)
        assertTrue(second.lastModified!!.isAfter(first.lastModified), "${first.lastModified} then ${second.lastModified}")
        assertTrue(first.createdAt!! <= first.lastModified!!)
    }

    @Test
    fun metadata_for_has_the_numeric_revision() {
        val parcel = CountedParcel(id = UUID.randomUUID(), label = "first")
        store.lightweightSession().use { it.store(parcel); it.saveChanges() }
        store.lightweightSession().use { it.store(CountedParcel(id = parcel.id, label = "second")); it.saveChanges() }

        val metadata = store.querySession().use { it.metadataFor(parcel) }!!

        assertEquals(2L, metadata.currentRevision)
        assertNull(metadata.currentVersion)
    }

    // marten#6417 (fixed in Marten 10.7.0): the statement names the session's tenant on a conjoined table
    @Test
    fun metadata_for_is_scoped_to_the_sessions_tenant() {
        val id = UUID.randomUUID()
        store.lightweightSession("red").use { it.store(TenantParcel(id = id, label = "red's")); it.saveChanges() }
        store.lightweightSession("blue").use { it.store(TenantParcel(id = id, label = "blue's")); it.saveChanges() }
        val probe = TenantParcel(id = id)

        assertEquals("red", store.querySession("red").use { it.metadataFor(probe) }!!.tenantId)
        assertEquals("blue", store.querySession("blue").use { it.metadataFor(probe) }!!.tenantId)
        assertNull(store.querySession("green").use { it.metadataFor(probe) })
    }
}

class DocumentMetadataFixture : StoreFixture("documents_metadata") {
    private val connection = SingleConnectionDataSource()

    override fun dataSource(): javax.sql.DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(Parcel::class.java)
            .registerDocumentType(AuditedParcel::class.java)
            .registerDocumentType(StampedParcel::class.java)
            .registerDocumentType(StrictParcel::class.java)
            .registerDocumentType(CountedParcel::class.java)
            .document(NamedMembers::class.java) { m ->
                m.metadata { md -> md.correlationId().mapTo("trace"); md.lastModifiedBy().mapTo("changedBy"); md.lastModified().mapTo("changedAt") }
            }
            .document(TenantParcel::class.java) { it.multiTenanted() }
            .document(BareParcel::class.java) { m -> m.metadata { md -> md.disableInformationalFields() } }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
    }
}
