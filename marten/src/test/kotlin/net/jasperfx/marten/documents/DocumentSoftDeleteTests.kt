package net.jasperfx.marten.documents

import net.jasperfx.marten.DeleteStyle
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.MetadataColumn
import net.jasperfx.marten.SoftDeleted
import net.jasperfx.marten.SoftDeletedAtMetadata
import net.jasperfx.marten.SoftDeletedMetadata
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.checkExists
import net.jasperfx.marten.delete
import net.jasperfx.marten.hardDelete
import net.jasperfx.marten.load
import net.jasperfx.marten.storage.DocumentTables
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.tables.IndexDefinition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

private val NIL = UUID(0L, 0L)

/** Soft-deleted in the mapping, with both members. */
internal class Folder(
    var id: UUID = NIL,
    var name: String = "",
    @SoftDeletedMetadata var deleted: Boolean = false,
    @SoftDeletedAtMetadata var deletedAt: Instant? = null,
)

/** Soft-deleted by the class annotation, with Marten's index on the deleted rows, and no member. */
@SoftDeleted(indexed = true) internal class Crate(var id: UUID = NIL, var name: String = "")

/** Soft-deleted and immutable: the members arrive through the constructor at a load. */
internal data class Receipt(
    val id: UUID,
    val total: Int,
    @SoftDeletedMetadata val deleted: Boolean = false,
    @SoftDeletedAtMetadata val deletedAt: OffsetDateTime? = null,
)

/** Soft-deleted under conjoined tenancy. */
internal class TenantFolder(var id: UUID = NIL, var name: String = "", @SoftDeletedMetadata var deleted: Boolean = false)

/** Not soft-deleted: `delete` removes the row. */
internal class Scrap(var id: UUID = NIL, var name: String = "")

internal class NotSoftDeleted(var id: UUID = NIL, @SoftDeletedMetadata var deleted: Boolean = false)

/**
 * Soft deletes (#37), the JVM's own tests beside `SoftDeleteCompliance`: the columns and their indexes, what
 * `delete` and `hardDelete` do to the row and to the document, and what a load, `checkExists` and a store make of a
 * soft-deleted row. Reading only the live rows, or only the deleted ones, is a query's, and comes with the query
 * model.
 */
class DocumentSoftDeleteTests : StoreContext<DocumentSoftDeleteFixture>(DocumentSoftDeleteFixture::class.java) {
    override fun beforeTest() {
        store.advanced.clean.deleteAllDocuments()
    }

    private fun <T : Any> mapping(type: Class<T>, configure: (StoreOptions.Builder) -> Unit = {}): DocumentMapping<*> {
        val options = StoreOptions.builder(NoDatabase).also(configure).build()
        return options.documentMappings.firstOrNull { it.documentType == type } ?: options.mappingForUnregistered(type)
    }

    private fun saved(vararg documents: Any, tenant: String? = null) {
        val session = if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)
        session.use { it.store(*documents); it.saveChanges() }
    }

    private fun rows(table: String): Int = TestDataSource().connection.use { conn ->
        val sql = net.jasperfx.weasel.SqlText().append("select count(*) from ")
            .appendIdentifier(net.jasperfx.weasel.DbObjectName(fixture.schemaName, table)).toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from identifiers and literals
            ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) }
        }
    }

    private fun indexes(table: String): Map<String, String> = TestDataSource().connection.use { conn ->
        conn.prepareStatement("select indexname, indexdef from pg_indexes where schemaname = ? and tablename = ? order by indexname").use { ps ->
            ps.setString(1, fixture.schemaName)
            ps.setString(2, table)
            ps.executeQuery().use { rs ->
                val found = LinkedHashMap<String, String>()
                while (rs.next()) found[rs.getString(1)] = rs.getString(2)
                found
            }
        }
    }

    // ---------------------------------------------------------------- the mapping (no database)

    @Test
    fun a_soft_deleted_type_has_martens_two_columns_and_the_index_on_the_flag() {
        val folder = mapping(Folder::class.java) { it.document(Folder::class.java) { m -> m.softDeleted() } }

        assertEquals(DeleteStyle.SOFT_DELETE, folder.deleteStyle)
        val table = DocumentTables.columnsOf(folder)
        assertEquals(listOf("id", "data", "mt_last_modified", "mt_version", "mt_dotnet_type", "mt_deleted", "mt_deleted_at"), table.columns.map { it.name })
        assertEquals(listOf("mt_doc_folder_idx_mt_deleted"), table.indexes.map { it.name.value })
        assertEquals("deleted", folder.metadataMember(MetadataColumn.SOFT_DELETED))
        assertEquals("deletedAt", folder.metadataMember(MetadataColumn.SOFT_DELETED_AT))
    }

    @Test
    fun the_class_annotation_and_the_policy_make_a_type_soft_deleted() {
        val crate = mapping(Crate::class.java)
        assertEquals(DeleteStyle.SOFT_DELETE, crate.deleteStyle)
        assertTrue(crate.deletedAtIndexed)
        val indexes = DocumentTables.columnsOf(crate).indexes
        assertEquals(listOf("mt_doc_crate_idx_mt_deleted", "mt_doc_crate_idx_mt_deleted_at"), indexes.map { it.name.value })
        assertEquals("mt_deleted", (indexes[1] as IndexDefinition).predicate, "Marten's index on the deleted rows only")

        assertEquals(DeleteStyle.REMOVE, mapping(Scrap::class.java).deleteStyle)
        val byPolicy = mapping(Scrap::class.java) { it.allDocumentsSoftDeleted() }
        assertEquals(DeleteStyle.SOFT_DELETE, byPolicy.deleteStyle, "Marten's AllDocumentsSoftDeleted")
        assertFalse(byPolicy.deletedAtIndexed)
    }

    @Test
    fun soft_delete_members_on_a_type_that_is_not_soft_deleted_are_refused() {
        val refused = assertThrows(InvalidDocumentException::class.java) { mapping(NotSoftDeleted::class.java) }
        assertTrue(refused.message!!.contains("must be soft-deleted"), refused.message)

    }

    @Test
    fun a_mapping_that_turns_the_soft_delete_of_an_annotated_class_off_turns_its_index_off_too() {
        val crate = mapping(Crate::class.java) { it.document(Crate::class.java) { m -> m.deleteStyle(DeleteStyle.REMOVE) } }

        assertEquals(DeleteStyle.REMOVE, crate.deleteStyle)
        assertFalse(crate.deletedAtIndexed)
        assertTrue(DocumentTables.columnsOf(crate).indexes.isEmpty())
    }

    // ---------------------------------------------------------------- the table

    @Test
    fun the_table_has_the_indexes_marten_creates() {
        val crate = indexes("mt_doc_crate")
        assertEquals(setOf("pkey_mt_doc_crate_id", "mt_doc_crate_idx_mt_deleted", "mt_doc_crate_idx_mt_deleted_at"), crate.keys)
        assertTrue(crate.getValue("mt_doc_crate_idx_mt_deleted_at").endsWith("WHERE mt_deleted"), crate.getValue("mt_doc_crate_idx_mt_deleted_at"))
        assertEquals(setOf("pkey_mt_doc_folder_id", "mt_doc_folder_idx_mt_deleted"), indexes("mt_doc_folder").keys)
    }

    // ---------------------------------------------------------------- delete

    @Test
    fun delete_keeps_the_row_and_marks_it() {
        val folder = Folder(id = UUID.randomUUID(), name = "taxes")
        saved(folder)

        store.lightweightSession().use { it.delete<Folder>(folder.id); it.saveChanges() }

        assertEquals(1, rows("mt_doc_folder"))
        val metadata = store.querySession().use { it.metadataFor(folder) }!!
        assertTrue(metadata.deleted)
        assertNotNull(metadata.deletedAt)
        // a load by id returns the document, saying that it is deleted: Marten's behaviour
        val loaded = store.querySession().use { it.load<Folder>(folder.id) }!!
        assertTrue(loaded.deleted)
        assertEquals(metadata.deletedAt, loaded.deletedAt)
        assertEquals("taxes", loaded.name)
    }

    @Test
    fun delete_by_document_marks_the_instance_at_the_call() {
        val folder = Folder(id = UUID.randomUUID(), name = "taxes")
        saved(folder)

        store.lightweightSession().use { session ->
            session.delete(folder)
            assertTrue(folder.deleted, "Marten sets ISoftDeleted.Deleted when the delete is queued")
            assertNotNull(folder.deletedAt)
            session.saveChanges()
        }

        assertTrue(store.querySession().use { it.metadataFor(folder) }!!.deleted)
    }

    @Test
    fun deleting_twice_keeps_the_time_of_the_first_delete() {
        val folder = Folder(id = UUID.randomUUID(), name = "taxes")
        saved(folder)
        store.lightweightSession().use { it.delete<Folder>(folder.id); it.saveChanges() }
        val first = store.querySession().use { it.metadataFor(folder) }!!.deletedAt

        store.lightweightSession().use { it.delete<Folder>(folder.id); it.saveChanges() }

        assertEquals(first, store.querySession().use { it.metadataFor(folder) }!!.deletedAt)
        // and a document that already says it is deleted is left as it is
        val loaded = store.querySession().use { it.load<Folder>(folder.id) }!!
        val at = loaded.deletedAt
        store.lightweightSession().use { it.delete(loaded); it.saveChanges() }
        assertSame(at, loaded.deletedAt)
    }

    @Test
    fun storing_a_soft_deleted_document_again_brings_it_back() {
        val folder = Folder(id = UUID.randomUUID(), name = "taxes")
        saved(folder)
        store.lightweightSession().use { it.delete<Folder>(folder.id); it.saveChanges() }

        saved(Folder(id = folder.id, name = "taxes, again"))

        val metadata = store.querySession().use { it.metadataFor(folder) }!!
        assertFalse(metadata.deleted, "every write resets mt_deleted, as in Marten")
        assertNull(metadata.deletedAt)
        val loaded = store.querySession().use { it.load<Folder>(folder.id) }!!
        assertFalse(loaded.deleted)
        assertNull(loaded.deletedAt)
        assertEquals("taxes, again", loaded.name)
    }

    @Test
    fun an_update_brings_a_soft_deleted_document_back_too() {
        val folder = Folder(id = UUID.randomUUID(), name = "taxes")
        saved(folder)
        store.lightweightSession().use { it.delete<Folder>(folder.id); it.saveChanges() }

        store.lightweightSession().use { it.update(Folder(id = folder.id, name = "updated")); it.saveChanges() }

        assertFalse(store.querySession().use { it.metadataFor(folder) }!!.deleted)
    }

    @Test
    fun check_exists_sees_a_soft_deleted_row() {
        val folder = Folder(id = UUID.randomUUID(), name = "taxes")
        saved(folder)
        store.lightweightSession().use { it.delete<Folder>(folder.id); it.saveChanges() }

        assertTrue(store.querySession().use { it.checkExists<Folder>(folder.id) }, "Marten's CheckExists has no mt_deleted term")
    }

    @Test
    fun an_immutable_document_reads_its_deletion_through_the_constructor() {
        val receipt = Receipt(UUID.randomUUID(), 12)
        saved(receipt)

        store.lightweightSession().use { session ->
            session.delete(receipt)
            assertFalse(receipt.deleted, "an immutable document is never changed")
            session.saveChanges()
        }

        val loaded = store.querySession().use { it.load<Receipt>(receipt.id) }!!
        assertTrue(loaded.deleted)
        assertNotNull(loaded.deletedAt)
        assertEquals(12, loaded.total)
    }

    @Test
    fun a_soft_delete_touches_only_the_sessions_tenant() {
        val id = UUID.randomUUID()
        saved(TenantFolder(id = id, name = "red's"), tenant = "red")
        saved(TenantFolder(id = id, name = "blue's"), tenant = "blue")

        store.lightweightSession("red").use { it.delete<TenantFolder>(id); it.saveChanges() }

        assertTrue(store.querySession("red").use { it.load<TenantFolder>(id) }!!.deleted)
        assertFalse(store.querySession("blue").use { it.load<TenantFolder>(id) }!!.deleted)
    }

    @Test
    fun an_identity_session_forgets_a_document_it_soft_deleted() {
        val folder = Folder(id = UUID.randomUUID(), name = "taxes")
        saved(folder)

        store.identitySession().use { session ->
            val first = session.load<Folder>(folder.id)!!
            session.delete(first)
            session.saveChanges()

            val again = session.load<Folder>(folder.id)!!
            assertTrue(again.deleted, "read again from the row, which is still there")
        }
    }

    // ---------------------------------------------------------------- hardDelete

    @Test
    fun hard_delete_removes_the_row_by_document_and_by_id() {
        val one = Folder(id = UUID.randomUUID(), name = "one")
        val two = Folder(id = UUID.randomUUID(), name = "two")
        val three = Folder(id = UUID.randomUUID(), name = "three")
        saved(one, two, three)
        store.lightweightSession().use { it.delete<Folder>(three.id); it.saveChanges() }

        store.lightweightSession().use { session ->
            session.hardDelete(one)
            session.hardDelete<Folder>(two.id)
            session.hardDelete<Folder>(three.id) // a soft-deleted row goes too
            assertFalse(one.deleted, "a hard delete does not mark the document")
            session.saveChanges()
        }

        assertEquals(0, rows("mt_doc_folder"))
        assertNull(store.querySession().use { it.load<Folder>(one.id) })
        assertNull(store.querySession().use { it.metadataFor(two) })
    }

    @Test
    fun on_a_type_that_is_not_soft_deleted_delete_and_hard_delete_both_remove_the_row() {
        val one = Scrap(id = UUID.randomUUID(), name = "one")
        val two = Scrap(id = UUID.randomUUID(), name = "two")
        saved(one, two)

        store.lightweightSession().use { it.delete(one); it.hardDelete(two); it.saveChanges() }

        assertEquals(0, rows("mt_doc_scrap"))
    }

    @Test
    fun a_soft_delete_and_a_store_ride_one_composite() {
        val gone = Folder(id = UUID.randomUUID(), name = "gone")
        saved(gone)
        val kept = Folder(id = UUID.randomUUID(), name = "kept")

        store.lightweightSession().use { session ->
            session.delete(gone)
            session.store(kept)
            session.saveChanges()
            assertEquals(1, session.requestCount)
        }

        assertTrue(store.querySession().use { it.metadataFor(gone) }!!.deleted)
        assertFalse(store.querySession().use { it.metadataFor(kept) }!!.deleted)
    }
}

class DocumentSoftDeleteFixture : StoreFixture("documents_soft_delete") {
    override fun configure(options: StoreOptions.Builder) {
        options.document(Folder::class.java) { it.softDeleted() }
            .registerDocumentType(Crate::class.java)
            .document(Receipt::class.java) { it.softDeleted() }
            .document(TenantFolder::class.java) { it.multiTenanted().softDeleted() }
            .registerDocumentType(Scrap::class.java)
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
    }
}
