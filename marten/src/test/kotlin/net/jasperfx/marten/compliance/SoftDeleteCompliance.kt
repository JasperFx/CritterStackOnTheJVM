package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceSoftDeletesFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceArchivable
import net.jasperfx.marten.delete
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Soft deletes: a deleted document stays in its table, marked.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/SoftDeleteCompliance.cs`, JasperFx 3.35.0. One fact is here:
 * every other one reads through a query (`Query<T>()`, the soft-delete operators, `DeleteWhere`, `UndoDeleteWhere`),
 * and the query model comes with `query-where-order`; the ledger lists them there, with the `OrPredicates` part.
 *
 * C#'s `LoadExcludesSoftDeletedDocuments` is false on this store, as on Marten's: a load by id returns a
 * soft-deleted document, with its members saying that it is deleted.
 */
class SoftDeleteCompliance : DocumentStorageComplianceSuite<ComplianceSoftDeletesFixture>(ComplianceSoftDeletesFixture::class.java) {
    private fun archivable(title: String) = ComplianceArchivable(id = UUID.randomUUID(), title = title)

    private fun delete(vararg documents: ComplianceArchivable) {
        lightweightSession().use { session ->
            for (document in documents) session.delete<ComplianceArchivable>(document.id)
            session.saveChanges()
        }
    }

    /** C#'s `LiveAndDeletedAsync`: one document left alone and one deleted. */
    private fun liveAndDeleted(): Pair<ComplianceArchivable, ComplianceArchivable> {
        val live = archivable("live")
        val deleted = archivable("deleted")
        persist(live, deleted)
        delete(deleted)
        return live to deleted
    }

    /** C#'s `ShouldLoadAsDeletedAsync`, on the branch of a store whose load does not leave soft-deleted documents out. */
    private fun shouldLoadAsDeleted(id: UUID) {
        val loaded = shouldNotBeNull(querySession().load(ComplianceArchivable::class.java, id))
        assertTrue(loaded.deleted)
        assertNotNull(loaded.deletedAt)
    }

    @Test
    fun a_soft_deleted_document_does_not_load_as_live() {
        val (live, deleted) = liveAndDeleted()

        shouldLoadAsDeleted(deleted.id)

        val loaded = querySession().load(ComplianceArchivable::class.java, live.id)
        assertFalse(shouldNotBeNull(loaded).deleted)
    }
}
