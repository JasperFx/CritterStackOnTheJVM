package net.jasperfx.marten.compliance

import net.jasperfx.documents.DocumentChangeSet
import net.jasperfx.documents.DocumentCommitListener
import net.jasperfx.documents.DocumentSessionOperations
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.fixture.DocumentStorageComplianceSuite
import net.jasperfx.marten.compliance.model.ComplianceWidget
import net.jasperfx.marten.test.StoreFixture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** One commit a [RecordingCommitListener] was told about: C#'s `(Session, Commit)` tuple. */
class RecordedCommit(val session: DocumentSessionOperations, val commit: DocumentChangeSet)

/**
 * Records every commit it is told about, so a suite can assert on what the store handed it.
 *
 * It keeps the [DocumentChangeSet] itself rather than copying the three collections out of it, and that is
 * deliberate: the contract promises the collections are snapshots, so a change set read after the session has moved
 * on must still answer correctly. A store that handed out a live view of its unit of work fails
 * [DocumentCommitListenerCompliance.the_change_set_survives_the_session_moving_on] rather than passing quietly.
 */
class RecordingCommitListener : DocumentCommitListener {
    private val recorded = ArrayList<RecordedCommit>()

    val commits: List<RecordedCommit>
        get() = synchronized(recorded) { ArrayList(recorded) }

    override fun afterCommit(session: DocumentSessionOperations, commit: DocumentChangeSet) {
        synchronized(recorded) { recorded.add(RecordedCommit(session, commit)) }
    }

    fun clear() {
        synchronized(recorded) { recorded.clear() }
    }
}

/**
 * The suite's configuration: the widget in `compliance_documents`, and two commit listeners on the store. Two, so
 * that "the store invoked a listener" cannot be mistaken for "the store invoked every listener": a store forwarding
 * only the first registration passes with one.
 */
class ComplianceCommitListenerFixture : StoreFixture("compliance_documents") {
    val listener = RecordingCommitListener()
    val second = RecordingCommitListener()

    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(ComplianceWidget::class.java)
            .commitListener(listener)
            .commitListener(second)
    }
}

/**
 * `DocumentCommitListener`: the post-commit session hook and the change set it receives (jasperfx#679).
 *
 * **This suite is the only thing standing between the contract and a silent no-op.** A store that declares the
 * interfaces perfectly and never calls the listener compiles clean and passes every other suite. The wiring is not
 * visible to the compiler at any point.
 *
 * **Two behaviors are deliberately NOT asserted, because the contract permits both answers:**
 * - **The empty unit of work.** A `saveChanges` with nothing enlisted need not raise a commit that wrote nothing.
 * - **A session enlisted in a caller's ambient transaction.** It belongs in each store's own tests.
 *
 * Ported from JasperFx.Events.ComplianceTests `Suites/DocumentCommitListenerCompliance.cs`, JasperFx 3.35.0.
 */
class DocumentCommitListenerCompliance :
    DocumentStorageComplianceSuite<ComplianceCommitListenerFixture>(ComplianceCommitListenerFixture::class.java) {
    private val listener: RecordingCommitListener get() = fixture.listener
    private val second: RecordingCommitListener get() = fixture.second

    override fun beforeTest() {
        super.beforeTest()
        listener.clear()
        second.clear()
    }

    private fun written(commit: DocumentChangeSet): List<Any> = commit.inserted() + commit.updated()

    @Test
    fun a_listener_fires_after_a_successful_commit() {
        persist(ComplianceWidget(id = UUID.randomUUID(), name = "Flange"))

        // The whole point of the suite. A store that declares both interfaces and never wires them
        // up reaches this line with an empty list and no compile error anywhere behind it.
        assertEquals(1, listener.commits.size)
    }

    @Test
    fun every_registered_listener_is_invoked() {
        persist(ComplianceWidget(id = UUID.randomUUID(), name = "Nacelle"))

        assertEquals(1, listener.commits.size)
        assertEquals(1, second.commits.size)
    }

    @Test
    fun each_commit_raises_its_own_callback() {
        val session = lightweightSession()

        session.store(ComplianceWidget(id = UUID.randomUUID(), name = "First"))
        session.saveChanges()

        session.store(ComplianceWidget(id = UUID.randomUUID(), name = "Second"))
        session.saveChanges()

        // Two commits, two callbacks -- and specifically not one callback carrying both, which is
        // what a store accumulating across the session's lifetime would produce.
        assertEquals(2, listener.commits.size)
        assertEquals(listOf("First"), written(listener.commits[0].commit).filterIsInstance<ComplianceWidget>().map { it.name })
        assertEquals(listOf("Second"), written(listener.commits[1].commit).filterIsInstance<ComplianceWidget>().map { it.name })
    }

    @Test
    fun the_change_set_carries_the_written_document() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Strut", weight = 7))

        val commit = listener.commits.single().commit

        // Inserted or Updated -- which of the two a first write lands in is the store's own
        // determination and is not held to a definition here. What is pinned is that it is in
        // exactly one of them, and that the document itself is what arrives.
        val widget = assertInstanceOf(ComplianceWidget::class.java, written(commit).single())
        assertEquals(id, widget.id)
        assertEquals("Strut", widget.name)
        assertEquals(7, widget.weight)

        assertTrue(commit.deleted().isEmpty())
    }

    @Test
    fun a_document_written_twice_is_reported_by_both_commits() {
        val id = UUID.randomUUID()
        persist(ComplianceWidget(id = id, name = "Original"))
        listener.clear()

        persist(ComplianceWidget(id = id, name = "Revised"))

        val commit = listener.commits.single().commit
        assertEquals("Revised", assertInstanceOf(ComplianceWidget::class.java, written(commit).single()).name)
    }

    @Test
    fun a_deleted_document_is_reported_by_type_and_identity() {
        val id = UUID.randomUUID()
        val widget = ComplianceWidget(id = id, name = "Doomed")
        persist(widget)
        listener.clear()

        lightweightSession().use { session ->
            session.delete(widget)
            session.saveChanges()
        }

        val commit = listener.commits.single().commit
        val deletion = commit.deleted().single()

        assertEquals(ComplianceWidget::class.java, deletion.documentType())
        // Deliberately not asserting the identity's runtime type beyond equality: a store is free to
        // hand back the raw Guid or its own wrapped identity, and the contract only says this names
        // the document that went.
        assertEquals(id, deletion.id())
    }

    @Test
    fun the_listener_does_not_fire_for_work_that_was_never_committed() {
        lightweightSession().use { session ->
            session.store(ComplianceWidget(id = UUID.randomUUID(), name = "Abandoned"))
            // Closed without saveChanges. This is the cheap version of the failed-commit
            // fact below and catches the same class of mistake -- a store that raises the callback
            // from store(), or from a finally around the commit, fires here.
        }

        assertTrue(listener.commits.isEmpty())
    }

    /**
     * Written as a biconditional rather than as "a failed commit does not fire", because there is no way through
     * the shared contract to make a commit fail that every store is obliged to honor. C# hands `SaveChangesAsync` a
     * token that is already cancelled, and a store that completes the commit anyway is not thereby wrong.
     *
     * The JVM has no cancellation token, so this save is made to fail another way that needs no cooperation from
     * the driver: a statement queued in the same unit of work that fails on the server. The fact asserts the
     * invariant the contract states either way: the callback happens if and only if the commit succeeded. A store
     * that fires on a rolled-back transaction fails it.
     */
    @Test
    fun the_listener_fires_if_and_only_if_the_commit_succeeded() {
        val id = UUID.randomUUID()
        val session = lightweightSession()
        session.store(ComplianceWidget(id = id, name = "Cancelled"))
        session.queueSqlCommand("select 1 / 0")

        var committed = true
        try {
            session.saveChanges()
        } catch (_: Exception) {
            committed = false
        }

        assertEquals(if (committed) 1 else 0, listener.commits.size)
        // and the commit is what the database says it is
        assertEquals(committed, querySession().checkExists(ComplianceWidget::class.java, id))
    }

    @Test
    fun the_committing_session_is_handed_to_the_listener() {
        persist(ComplianceWidget(id = UUID.randomUUID(), name = "Cowling"))

        val session = listener.commits.single().session

        // Not asserted to be the same instance the suite opened: a store is free to hand over a
        // wrapper. What the contract promises is that a usable session arrives, so the listener can
        // query or enlist further work from it.
        assertNotNull(session)
    }

    /**
     * The snapshot requirement, and the one fact here that a store can fail while doing everything else right: a
     * store forwarding its live unit of work answers correctly inside the callback and empty by the time anyone
     * reads it again.
     */
    @Test
    fun the_change_set_survives_the_session_moving_on() {
        val id = UUID.randomUUID()

        val session = lightweightSession()
        session.store(ComplianceWidget(id = id, name = "Persistent"))
        session.saveChanges()

        val commit = listener.commits.single().commit

        // Move the session well past the commit the listener was told about.
        session.store(ComplianceWidget(id = UUID.randomUUID(), name = "Later"))
        session.saveChanges()

        assertEquals(id, assertInstanceOf(ComplianceWidget::class.java, written(commit).single()).id)
    }
}
