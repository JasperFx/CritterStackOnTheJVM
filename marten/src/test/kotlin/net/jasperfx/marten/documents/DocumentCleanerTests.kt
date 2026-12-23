package net.jasperfx.marten.documents

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.sessions.SessionImpl
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

internal data class CleanTarget(val id: UUID = UUID.randomUUID(), var number: Int = 0)
internal data class CleanUser(val id: UUID = UUID.randomUUID(), var name: String = "")
internal data class CleanIssue(val id: UUID = UUID.randomUUID(), var title: String = "")
internal data class CleanCompany(val id: UUID = UUID.randomUUID(), var name: String = "")
internal data class CleanNeverStored(val id: UUID = UUID.randomUUID())

/**
 * The document cleaners of the store (#35): Marten's `IDocumentCleaner`, on `store.advanced.clean`. Ported from
 * `CoreTests.DocumentCleanerTests`; a fact that has an original keeps its name. Marten counts with LINQ; the JVM has
 * no query model yet, so the rows are counted in the tables. `completely_remove_everything`, `delete_all_event_data`
 * and `CanCleanSequences` are in `StoreCleanerAndStatisticsTests`; `delete_except_types_async` is the same call on
 * the JVM, which has one form.
 */
class DocumentCleanerTests : OneOffConfigurationsContext("documents_cleaner") {
    private val cleaner get() = store.advanced.clean

    private fun DocumentSession.storeDocument(document: Any) = (this as SessionImpl).storeDocument(document)

    private fun saved(vararg documents: Any) {
        for (document in documents) session.storeDocument(document)
        session.saveChanges()
    }

    private fun rows(table: String): Long = StoreTesting.scalarLong(TestDataSource(),
        SqlText().append("select count(*) from ").appendIdentifier(DbObjectName(Identifier.of(schemaName), Identifier.of(table))).toString())

    private fun exists(table: String) = StoreTesting.relationExists(TestDataSource(), schemaName, table)

    @Test
    fun clean_table() {
        saved(CleanTarget(number = 1), CleanTarget(number = 2), CleanTarget(number = 3), CleanTarget(number = 4), CleanUser(name = "kept"))
        assertEquals(4L, rows("mt_doc_cleantarget"))

        cleaner.deleteDocumentsByType(CleanTarget::class.java)

        assertEquals(0L, rows("mt_doc_cleantarget"))
        assertEquals(1L, rows("mt_doc_cleanuser"), "another type keeps its documents")
    }

    @Test
    fun delete_all_documents() {
        saved(CleanTarget(number = 1), CleanTarget(number = 2), CleanUser(), CleanIssue(), CleanCompany())

        cleaner.deleteAllDocuments()

        assertEquals(0L, rows("mt_doc_cleantarget"))
        assertEquals(0L, rows("mt_doc_cleanuser"))
        assertEquals(0L, rows("mt_doc_cleanissue"))
        assertEquals(0L, rows("mt_doc_cleancompany"))
    }

    @Test
    fun delete_all_documents_empties_a_table_no_store_in_this_jvm_has_mapped() {
        saved(CleanTarget(number = 1))
        // another store, which never heard of CleanTarget: Marten truncates every mt_doc_ table it finds in the schema
        val other = separateStore()
        other.advanced.clean.deleteAllDocuments()
        assertEquals(0L, rows("mt_doc_cleantarget"))
    }

    @Test
    fun delete_all_documents_empties_the_event_tables_too_and_keeps_the_projection_floors_as_marten_does() {
        store.storage.ensureEventStorageExists()
        StoreTesting.appendEvents(store.options, UUID.randomUUID(), 3)
        saved(CleanTarget(number = 1))
        TestDataSource().connection.use { conn ->
            conn.createStatement().use { it.execute("insert into documents_cleaner.mt_event_progression (name, last_seq_id) values ('Totals:All', 3)") }
        }
        val floors = exists("mt_event_projection_floors")
        if (floors) TestDataSource().connection.use { conn ->
            conn.createStatement().use { it.execute("insert into documents_cleaner.mt_event_projection_floors (name, tenant_id, floor) values ('Totals:All', '*DEFAULT*', 2)") }
        }

        cleaner.deleteAllDocuments()

        assertEquals(0L, rows("mt_doc_cleantarget"))
        assertEquals(0L, rows("mt_events"), "Marten's DeleteAllDocumentsAsync truncates every mt_ table of the schema, the events with them")
        assertEquals(0L, rows("mt_streams"))
        assertEquals(0L, rows("mt_event_progression"))
        if (floors) assertEquals(1L, rows("mt_event_projection_floors"), "the two tables Marten leaves out keep their rows")
    }

    @Test
    fun delete_all_documents_on_an_empty_schema_does_nothing() {
        storeOptions { it.autoCreate(AutoCreate.NONE) }
        cleaner.deleteAllDocuments()
        assertEquals(emptyList<String>(), StoreTesting.martenObjects(TestDataSource(), schemaName))
    }

    @Test
    fun completely_remove_document_type() {
        saved(CleanTarget(number = 1), CleanTarget(number = 2))
        assertTrue(exists("mt_doc_cleantarget"))

        cleaner.completelyRemove(CleanTarget::class.java)

        assertFalse(exists("mt_doc_cleantarget"))
    }

    @Test
    fun a_completely_removed_type_gets_its_table_again_at_its_next_use() {
        val first = CleanTarget(number = 1)
        saved(first)
        cleaner.completelyRemove(CleanTarget::class.java)

        val second = CleanTarget(number = 2)
        saved(second)

        assertEquals(1L, rows("mt_doc_cleantarget"), "the store forgot that the table was there, and created it again")
        assertNotNull(session.load(CleanTarget::class.java, second.id))
    }

    @Test
    fun delete_except_types() {
        saved(CleanTarget(number = 1), CleanTarget(number = 2), CleanUser(), CleanIssue(), CleanCompany())

        cleaner.deleteDocumentsExcept(CleanTarget::class.java, CleanUser::class.java)

        // not cleaned off
        assertEquals(2L, rows("mt_doc_cleantarget"))
        assertEquals(1L, rows("mt_doc_cleanuser"))

        // should be cleaned off
        assertEquals(0L, rows("mt_doc_cleanissue"))
        assertEquals(0L, rows("mt_doc_cleancompany"))
    }

    @Test
    fun delete_except_types_passes_over_a_mapped_type_that_has_no_table() {
        storeOptions { it.registerDocumentType(CleanNeverStored::class.java) }
        saved(CleanIssue())

        cleaner.deleteDocumentsExcept(CleanTarget::class.java)

        assertEquals(0L, rows("mt_doc_cleanissue"))
        assertFalse(exists("mt_doc_cleanneverstored"), "nothing is created for a type that has nothing to delete")
    }

    @Test
    fun deleting_the_documents_of_a_type_the_store_has_not_seen_maps_it_and_creates_its_table() {
        cleaner.deleteDocumentsByType(CleanNeverStored::class.java)
        assertTrue(exists("mt_doc_cleanneverstored"), "as Marten does: the storage is ensured, then emptied")
        assertEquals(0L, rows("mt_doc_cleanneverstored"))
    }

    @Test
    fun the_cleaners_work_on_a_conjoined_and_revisioned_type_for_every_tenant() {
        storeOptions { it.document(CleanCompany::class.java) { m -> m.multiTenanted().useNumericRevisions(true) } }
        store.lightweightSession("tenant-a").use { it.storeDocument(CleanCompany(name = "a")); it.saveChanges() }
        store.lightweightSession("tenant-b").use { it.storeDocument(CleanCompany(name = "b")); it.saveChanges() }
        assertEquals(2L, rows("mt_doc_cleancompany"))

        cleaner.deleteDocumentsByType(CleanCompany::class.java)

        assertEquals(0L, rows("mt_doc_cleancompany"), "a cleaner is not tenanted: it empties the table")
    }
}
