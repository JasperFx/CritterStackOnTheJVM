package net.jasperfx.marten.compliance

import net.jasperfx.marten.compliance.fixture.ComplianceRevisionsFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceLedgerEntry
import net.jasperfx.weasel.ConcurrencyException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Numeric revisions: what an explicit revision means. It is the revision the caller asks the document to become,
 * accepted only when strictly greater than the stored one, and written as given; 0 is "the next one" and always
 * wins. A new document carrying a revision lands at exactly that revision.
 *
 * Every fact goes through `store` and the document's own revision member: `store` takes the member's value as the
 * revision, so setting it before storing names the revision. The stored revision is read off a freshly loaded
 * document.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/NumericRevisionCompliance.cs`, JasperFx 3.35.0
 * (`NumericRevisionComplianceBase` and `NumericRevisionCompliance`, as one class: the JVM runs one document type).
 */
class NumericRevisionCompliance : DocumentStorageComplianceSuite<ComplianceRevisionsFixture>(ComplianceRevisionsFixture::class.java) {
    /** C#'s `StoreAsync`: one document at the named revision, in a session of its own. A fresh instance every time. */
    private fun store(id: UUID, customer: String, version: Int) {
        store.lightweightSession().use { session ->
            session.store(ComplianceLedgerEntry(id = id, customer = customer, amount = 100, version = version))
            session.saveChanges()
        }
    }

    private fun storeShouldBeRefused(id: UUID, customer: String, version: Int): ConcurrencyException =
        assertThrows(ConcurrencyException::class.java) { store(id, customer, version) }

    private fun load(id: UUID): ComplianceLedgerEntry =
        store.querySession().use { query -> shouldNotBeNull(query.load(ComplianceLedgerEntry::class.java, id)) }

    private fun storedRevision(id: UUID): Int = load(id).version

    private fun storedCustomer(id: UUID): String = load(id).customer

    @Test
    fun a_new_document_lands_at_revision_one() {
        val id = UUID.randomUUID()

        store(id, "Acme", 0)

        assertEquals(1, storedRevision(id))
    }

    @Test
    fun a_new_document_lands_at_an_explicit_revision() {
        val id = UUID.randomUUID()

        store(id, "Acme, imported at seven", 7)

        assertEquals(7, storedRevision(id))
        assertEquals("Acme, imported at seven", storedCustomer(id))
    }

    @Test
    fun an_explicit_insert_revision_becomes_the_stored_revision() {
        val id = UUID.randomUUID()
        store(id, "Acme, imported at seven", 7)

        // the strictly-greater guard now applies from 7, not from 1
        storeShouldBeRefused(id, "Acme, stale", 7)

        // and auto counts on from 7 rather than restarting
        store(id, "Acme, moved on", 0)
        assertEquals(8, storedRevision(id))
        assertEquals("Acme, moved on", storedCustomer(id))
    }

    @Test
    fun an_auto_revision_increments_the_stored_value() {
        val id = UUID.randomUUID()

        store(id, "Acme", 0)
        store(id, "Acme, renamed", 0)
        store(id, "Acme, renamed twice", 0)

        assertEquals(3, storedRevision(id))
        assertEquals("Acme, renamed twice", storedCustomer(id))
    }

    @Test
    fun an_explicit_revision_greater_than_the_stored_one_is_accepted() {
        val id = UUID.randomUUID()
        store(id, "Acme", 0)

        store(id, "Acme, revised", 2)

        assertEquals(2, storedRevision(id))
        assertEquals("Acme, revised", storedCustomer(id))
    }

    @Test
    fun an_explicit_revision_equal_to_the_stored_one_is_refused() {
        val id = UUID.randomUUID()
        store(id, "Acme", 0)
        assertEquals(1, storedRevision(id))

        storeShouldBeRefused(id, "Acme, stale", 1)

        // refused rather than partially applied
        assertEquals(1, storedRevision(id))
        assertEquals("Acme", storedCustomer(id))
    }

    @Test
    fun an_explicit_revision_below_the_stored_one_is_refused() {
        val id = UUID.randomUUID()
        store(id, "Acme", 0)
        store(id, "Acme, second", 0)
        store(id, "Acme, third", 0)
        assertEquals(3, storedRevision(id))

        storeShouldBeRefused(id, "Acme, way behind", 2)

        assertEquals(3, storedRevision(id))
        assertEquals("Acme, third", storedCustomer(id))
    }

    @Test
    fun an_explicit_revision_may_jump_non_contiguously() {
        val id = UUID.randomUUID()
        store(id, "Acme", 0)
        store(id, "Acme, second", 0)
        store(id, "Acme, third", 0)
        assertEquals(3, storedRevision(id))

        store(id, "Acme, imported", 10)

        assertEquals(10, storedRevision(id))
        assertEquals("Acme, imported", storedCustomer(id))
    }

    @Test
    fun an_auto_revision_wins_even_when_the_stored_revision_is_far_ahead() {
        val id = UUID.randomUUID()
        store(id, "Acme", 0)
        store(id, "Acme, imported", 10)

        store(id, "Acme, after the jump", 0)

        assertEquals(11, storedRevision(id))
        assertEquals("Acme, after the jump", storedCustomer(id))
    }
}
