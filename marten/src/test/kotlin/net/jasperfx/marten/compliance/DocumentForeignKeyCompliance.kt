package net.jasperfx.marten.compliance

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.compliance.fixture.ComplianceForeignKeysExternalFixture
import net.jasperfx.marten.compliance.fixture.ComplianceForeignKeysFixture
import net.jasperfx.marten.compliance.fixture.ComplianceForeignKeysHierarchyFixture
import net.jasperfx.marten.compliance.fixture.ComplianceForeignKeysIdentityFixture
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.weasel.CommandException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** The referenced document of [DocumentForeignKeyCompliance]. */
class ComplianceFkAuthor(var id: UUID = UUID(0L, 0L), var name: String = "")

/** References an author with the default delete action: a referenced author cannot be deleted. */
class ComplianceFkIssue(var id: UUID = UUID(0L, 0L), var authorId: UUID? = null, var title: String = "")

/** References an author with `ON DELETE CASCADE`. */
class ComplianceFkComment(var id: UUID = UUID(0L, 0L), var authorId: UUID? = null, var text: String = "")

/**
 * Keyed by the id of the author it belongs to, with that identity as the foreign key: a profile exists only
 * alongside its author.
 */
class ComplianceFkProfile(var id: UUID = UUID(0L, 0L), var bio: String = "")

/** The second referenced document of the hierarchy fact. */
class ComplianceFkBoard(var id: UUID = UUID(0L, 0L))

/**
 * A hierarchy root carrying two foreign keys, after Marten's `Bug_1429_fk_ordering_problems`: the store has to order
 * the sub-classes' inserts after both referenced documents.
 */
open class ComplianceFkCard(var id: UUID = UUID(0L, 0L), var authorId: UUID = UUID(0L, 0L), var boardId: UUID = UUID(0L, 0L))

class ComplianceFkTaskCard(id: UUID = UUID(0L, 0L), authorId: UUID = UUID(0L, 0L), boardId: UUID = UUID(0L, 0L), var task: String = "") :
    ComplianceFkCard(id, authorId, boardId)

class ComplianceFkNoteCard(id: UUID = UUID(0L, 0L), authorId: UUID = UUID(0L, 0L), boardId: UUID = UUID(0L, 0L), var note: String = "") :
    ComplianceFkCard(id, authorId, boardId)

/** References a row of a table the store does not own, by an integer key. */
class ComplianceFkInvoice(var id: UUID = UUID(0L, 0L), var customerCode: Int? = null)

/**
 * Foreign keys between documents, and from a document to a table outside the store (jasperfx#1488, part 2).
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentForeignKeyCompliance.cs` at the JasperFx tag v3.38.1,
 * the release Marten 10.7.0 pins (the suite first shipped in 3.36.0). That is ahead of the 3.35.0 the compliance
 * ledger is pinned to; the ledger lists it apart, from `docs/marten/ledger/ahead.tsv`. That suite was ported from Marten's
 * `CoreTests.ForeignKeys.foreign_keys` and `Bug_1429_fk_ordering_problems`, with Polecat's
 * `document_foreign_key_tests` and Fisher's `document_foreign_keys` checked for the same behaviour. Three things are
 * pinned: the constraint is real (a write that would break it is refused at `saveChanges()`), the store orders the
 * writes of one unit of work so that a valid change set never trips it whatever order the session was given them in,
 * and deleting a referenced document does what the key declares (refused by default, the referencing documents
 * removed with it under cascade).
 *
 * Left with the stores: the DDL itself (constraint names, the index on the referencing column, re-applying the
 * configuration), cycle detection between declared keys, and keys on a custom identity member. Those are in
 * `DocumentForeignKeyTests`.
 *
 * The C# suite switches its fixture between four configurations (`useConfigurationAsync`). Here each is a fixture of
 * its own, in the schema the C# configuration names, and a fact that needs another one than the suite's takes it as
 * a parameter. The four capability gates are dropped: the JVM store has all four. A refused write is weasel's
 * `CommandException`, the twin of Marten's `MartenCommandException`, which Marten's fixture names as its
 * `ForeignKeyViolationExceptionType`.
 */
class DocumentForeignKeyCompliance : DocumentStorageComplianceSuite<ComplianceForeignKeysFixture>(ComplianceForeignKeysFixture::class.java) {
    private var configured: DocumentStore? = null

    override val store: DocumentStore get() = configured ?: super.store

    /** C#'s `useConfigurationAsync`: the rest of the fact runs on [fixture]'s store, emptied. */
    private fun useConfiguration(fixture: StoreFixture) {
        configured = fixture.store
        fixture.store.advanced.clean.deleteAllDocuments()
    }

    /** C#'s `shouldBeRefusedAsync`: the write fails at the save with the store's foreign key violation. */
    private fun shouldBeRefused(write: (DocumentSession) -> Unit) {
        assertThrows(CommandException::class.java) {
            store.lightweightSession().use { session ->
                write(session)
                session.saveChanges()
            }
        }
    }

    private fun <T : Any> load(type: Class<T>, id: UUID): T? = store.querySession().use { query -> query.load(type, id) }

    @Test
    fun a_document_with_no_reference_is_unconstrained() {
        val issue = ComplianceFkIssue(id = UUID.randomUUID(), title = "Unassigned")
        persist(issue)

        assertNull(shouldNotBeNull(load(ComplianceFkIssue::class.java, issue.id)).authorId)
    }

    @Test
    fun a_reference_to_an_existing_document_is_accepted() {
        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        persist(author)

        val issue = ComplianceFkIssue(id = UUID.randomUUID(), authorId = author.id)
        persist(issue)

        assertEquals(author.id, shouldNotBeNull(load(ComplianceFkIssue::class.java, issue.id)).authorId)
    }

    @Test
    fun a_reference_to_a_missing_document_is_refused() {
        val issue = ComplianceFkIssue(id = UUID.randomUUID(), authorId = UUID.randomUUID())

        shouldBeRefused { session -> session.insert(issue) }

        assertNull(load(ComplianceFkIssue::class.java, issue.id))
    }

    @Test
    fun a_reference_can_move_to_another_existing_document() {
        val first = ComplianceFkAuthor(id = UUID.randomUUID(), name = "First")
        val second = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Second")
        val issue = ComplianceFkIssue(id = UUID.randomUUID(), authorId = first.id)
        store.lightweightSession().use { session ->
            session.store(first, second)
            session.store(issue)
            session.saveChanges()
        }

        issue.authorId = second.id
        persist(issue)

        assertEquals(second.id, shouldNotBeNull(load(ComplianceFkIssue::class.java, issue.id)).authorId)
    }

    @Test
    fun a_reference_can_be_cleared() {
        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        val issue = ComplianceFkIssue(id = UUID.randomUUID(), authorId = author.id)
        store.lightweightSession().use { session ->
            session.store(author)
            session.store(issue)
            session.saveChanges()
        }

        issue.authorId = null
        persist(issue)

        assertNull(shouldNotBeNull(load(ComplianceFkIssue::class.java, issue.id)).authorId)
    }

    @Test
    fun moving_a_reference_to_a_missing_document_is_refused() {
        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        val issue = ComplianceFkIssue(id = UUID.randomUUID(), authorId = author.id)
        store.lightweightSession().use { session ->
            session.store(author)
            session.store(issue)
            session.saveChanges()
        }

        val moved = ComplianceFkIssue(id = issue.id, authorId = UUID.randomUUID())
        shouldBeRefused { session -> session.update(moved) }

        assertEquals(author.id, shouldNotBeNull(load(ComplianceFkIssue::class.java, issue.id)).authorId)
    }

    @Test
    fun deleting_the_referencing_document_leaves_the_referenced_one() {
        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        val issue = ComplianceFkIssue(id = UUID.randomUUID(), authorId = author.id)
        store.lightweightSession().use { session ->
            session.store(author)
            session.store(issue)
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            session.delete(issue)
            session.saveChanges()
        }

        assertNull(load(ComplianceFkIssue::class.java, issue.id))
        shouldNotBeNull(load(ComplianceFkAuthor::class.java, author.id))
    }

    @Test
    fun deleting_a_referenced_document_is_refused_by_default() {
        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        val issue = ComplianceFkIssue(id = UUID.randomUUID(), authorId = author.id)
        store.lightweightSession().use { session ->
            session.store(author)
            session.store(issue)
            session.saveChanges()
        }

        shouldBeRefused { session -> session.delete(ComplianceFkAuthor::class.java, author.id) }

        shouldNotBeNull(load(ComplianceFkAuthor::class.java, author.id))
        shouldNotBeNull(load(ComplianceFkIssue::class.java, issue.id))
    }

    @Test
    fun deleting_a_referenced_document_cascades_when_the_key_says_so() {
        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        val comment = ComplianceFkComment(id = UUID.randomUUID(), authorId = author.id, text = "First!")
        val unrelated = ComplianceFkComment(id = UUID.randomUUID(), text = "Anonymous")
        store.lightweightSession().use { session ->
            session.store(author)
            session.store(comment, unrelated)
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            session.delete(ComplianceFkAuthor::class.java, author.id)
            session.saveChanges()
        }

        assertNull(load(ComplianceFkAuthor::class.java, author.id))
        assertNull(load(ComplianceFkComment::class.java, comment.id))
        shouldNotBeNull(load(ComplianceFkComment::class.java, unrelated.id))
    }

    /** The referencing document is handed to the session before the document it references, in one unit of work. */
    @Test
    fun inserts_are_ordered_so_a_reference_never_precedes_its_document() {
        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        val issue = ComplianceFkIssue(id = UUID.randomUUID(), authorId = author.id)

        store.lightweightSession().use { session ->
            session.store(issue)
            session.store(author)
            session.saveChanges()
        }

        assertEquals(author.id, shouldNotBeNull(load(ComplianceFkIssue::class.java, issue.id)).authorId)
    }

    /**
     * The referenced document is deleted before the document that references it, in one unit of work. Valid as a
     * change set, so the store has to delete the referencing document first.
     */
    @Test
    fun deletes_are_ordered_so_a_document_outlives_its_references() {
        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        val issue = ComplianceFkIssue(id = UUID.randomUUID(), authorId = author.id)
        store.lightweightSession().use { session ->
            session.store(author)
            session.store(issue)
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            session.delete(ComplianceFkAuthor::class.java, author.id)
            session.delete(ComplianceFkIssue::class.java, issue.id)
            session.saveChanges()
        }

        assertNull(load(ComplianceFkAuthor::class.java, author.id))
        assertNull(load(ComplianceFkIssue::class.java, issue.id))
    }

    /** A document keyed by the id of the document it references (Marten's `id_can_be_a_foreign_key`). */
    @Test
    fun the_identity_can_be_the_foreign_key(identity: ComplianceForeignKeysIdentityFixture) {
        useConfiguration(identity)

        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        val profile = ComplianceFkProfile(id = author.id, bio = "Writes things")
        store.lightweightSession().use { session ->
            session.store(profile)
            session.store(author)
            session.saveChanges()
        }

        shouldNotBeNull(load(ComplianceFkProfile::class.java, profile.id))

        shouldBeRefused { session -> session.insert(ComplianceFkProfile(id = UUID.randomUUID(), bio = "Nobody")) }

        store.lightweightSession().use { session ->
            session.delete(ComplianceFkAuthor::class.java, author.id)
            session.saveChanges()
        }

        assertNull(load(ComplianceFkProfile::class.java, profile.id))
    }

    /**
     * Marten's `Bug_1429_fk_ordering_problems`: sub-classes in one hierarchy table, each referencing two other
     * documents, with one of the referenced documents handed to the session last.
     */
    @Test
    fun sub_classes_referencing_two_documents_are_written_after_both(hierarchy: ComplianceForeignKeysHierarchyFixture) {
        useConfiguration(hierarchy)

        val author = ComplianceFkAuthor(id = UUID.randomUUID(), name = "Ann")
        val board = ComplianceFkBoard(id = UUID.randomUUID())
        val task = ComplianceFkTaskCard(id = UUID.randomUUID(), authorId = author.id, boardId = board.id, task = "Write the suite")
        val note = ComplianceFkNoteCard(id = UUID.randomUUID(), authorId = author.id, boardId = board.id, note = "Remember Fisher")

        store.lightweightSession().use { session ->
            session.store(author)
            session.store(task)
            session.store(note)
            session.store(board)
            session.saveChanges()
        }

        val loadedTask = load(ComplianceFkCard::class.java, task.id)
        assertTrue(loadedTask is ComplianceFkTaskCard)
        assertEquals(board.id, loadedTask!!.boardId)
        val loadedNote = load(ComplianceFkCard::class.java, note.id)
        assertTrue(loadedNote is ComplianceFkNoteCard)
        assertEquals(author.id, loadedNote!!.authorId)
    }

    @Test
    fun a_reference_to_an_existing_external_row_is_accepted(external: ComplianceForeignKeysExternalFixture) {
        useConfiguration(external)
        external.insertExternalRows(1, 2)

        val invoice = ComplianceFkInvoice(id = UUID.randomUUID(), customerCode = 2)
        persist(invoice)

        assertEquals(2, shouldNotBeNull(load(ComplianceFkInvoice::class.java, invoice.id)).customerCode)
    }

    @Test
    fun a_reference_to_a_missing_external_row_is_refused(external: ComplianceForeignKeysExternalFixture) {
        useConfiguration(external)
        external.insertExternalRows(1, 2)

        val invoice = ComplianceFkInvoice(id = UUID.randomUUID(), customerCode = 404)
        shouldBeRefused { session -> session.insert(invoice) }

        assertNull(load(ComplianceFkInvoice::class.java, invoice.id))
    }
}
