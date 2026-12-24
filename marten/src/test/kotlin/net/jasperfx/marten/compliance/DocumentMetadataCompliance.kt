package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceDocumentMetadataFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceAuditedNote
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The session's tracking metadata on a document: the correlation id, the causation id and the user name of the
 * session that wrote it, copied onto the members mapped to them.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentMetadataCompliance.cs`, JasperFx 3.35.0. The two
 * timestamp facts (`created_does_not_move_on_an_update`, `last_modified_moves_forward_on_an_update`) read through
 * `IDocumentStoreDiagnostics`, which comes with `diagnostics-explorer`; the ledger lists them there, and
 * `DocumentMetadataTests` covers what they assert through `session.metadataFor`.
 */
class DocumentMetadataCompliance :
    DocumentStorageComplianceSuite<ComplianceDocumentMetadataFixture>(ComplianceDocumentMetadataFixture::class.java) {

    /** C#'s `SaveTrackedAsync`: store the note in a session that carries the three values (`SetSessionMetadata`). */
    private fun saveTracked(note: ComplianceAuditedNote, correlationId: String, causationId: String, userName: String) {
        lightweightSession().use { session ->
            session.correlationId = correlationId
            session.causationId = causationId
            session.lastModifiedBy = userName
            session.store(note)
            session.saveChanges()
        }
    }

    private fun loadNote(id: UUID): ComplianceAuditedNote =
        store.querySession().use { query -> shouldNotBeNull(query.load(ComplianceAuditedNote::class.java, id)) }

    @Test
    fun a_tracked_document_carries_the_sessions_metadata() {
        val note = ComplianceAuditedNote(id = UUID.randomUUID(), text = "first")

        saveTracked(note, "correlation-1", "causation-1", "alice")

        val loaded = loadNote(note.id)
        assertEquals("correlation-1", loaded.correlationId)
        assertEquals("causation-1", loaded.causationId)
        assertEquals("alice", loaded.lastModifiedBy)
    }

    @Test
    fun the_session_wins_over_values_already_on_the_document() {
        val note = ComplianceAuditedNote(
            id = UUID.randomUUID(), text = "stale", correlationId = "on-the-document", causationId = "on-the-document",
            lastModifiedBy = "on-the-document",
        )

        saveTracked(note, "correlation-2", "causation-2", "bob")

        val loaded = loadNote(note.id)
        assertEquals("correlation-2", loaded.correlationId)
        assertEquals("causation-2", loaded.causationId)
        assertEquals("bob", loaded.lastModifiedBy)
    }

    @Test
    fun each_save_restamps_the_tracking_metadata() {
        val note = ComplianceAuditedNote(id = UUID.randomUUID(), text = "first")
        saveTracked(note, "correlation-a", "causation-a", "alice")

        val edited = loadNote(note.id)
        edited.text = "second"
        saveTracked(edited, "correlation-b", "causation-b", "bob")

        val loaded = loadNote(note.id)
        assertEquals("second", loaded.text)
        assertEquals("correlation-b", loaded.correlationId)
        assertEquals("causation-b", loaded.causationId)
        assertEquals("bob", loaded.lastModifiedBy)
    }
}
