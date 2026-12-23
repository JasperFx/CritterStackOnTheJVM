package net.jasperfx.marten.documents

import net.jasperfx.documents.DocumentChangeSet
import net.jasperfx.documents.DocumentSaveListener
import net.jasperfx.documents.DocumentSessionOperations
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.checkExists
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * A queued operation joins the commit (#36): the JVM's own seam for what an outbox or any other writer needs, a
 * statement of its own in the session's one composite.
 *
 * [DocumentSession.queueOperation] takes a [StorageOperation]: its statement rides the save's composite, its
 * `postprocess` reads its own result before the commit and may fail the save, it is sent once, and a save listener
 * may queue one into the save that called it.
 *
 * These are the JVM's own tests. JasperFx's `IDbTransactionParticipant` facts (`DocumentWriteContractCompliance`,
 * the five `a_participant_*` facts) hand a participant the session's connection and transaction; they are deferred
 * in the ledger to the node that exposes a session's connection (issue #20) and are not ported here.
 */
class QueuedOperationTests : StoreContext<DocumentCallsFixture>(DocumentCallsFixture::class.java) {
    private val parts get() = DbObjectName(fixture.schemaName, "mt_doc_part")

    /** Asks, inside the unit of work, whether a part is there: a statement of its own in the session's composite. */
    private inner class RecordingOperation(private val lookFor: UUID = UUID.randomUUID(), private val thenThrow: Boolean = false) : StorageOperation {
        var calls = 0
        var sawTheDocument = false

        override val returnsRows get() = true

        override fun configureCommand(builder: CommandBuilder) {
            builder.append("select exists(select 1 from ").appendIdentifier(parts).append(" where id = ").appendParameter(lookFor).append(")")
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            calls++
            val rows = result.resultSet
            sawTheDocument = rows != null && rows.next() && rows.getBoolean(1)
            if (thenThrow) failures.add(IllegalStateException("The queued operation refuses this commit"))
        }
    }

    @Test
    fun a_queued_operation_runs_in_the_composite_with_the_documents() {
        val id = UUID.randomUUID()
        val participant = RecordingOperation(lookFor = id)

        store.lightweightSession().use { session ->
            session.store(Part(id, "With a participant"))
            session.queueOperation(participant)
            session.saveChanges()
        }

        assertEquals(1, participant.calls)
        // its statement ran in the transaction that stored the document, after it and before the commit
        assertTrue(participant.sawTheDocument)
        assertTrue(store.querySession().use { it.checkExists<Part>(id) })
    }

    @Test
    fun a_queued_operation_that_reports_a_failure_rolls_the_documents_back() {
        val id = UUID.randomUUID()
        val participant = RecordingOperation(lookFor = id, thenThrow = true)

        store.lightweightSession().use { session ->
            session.store(Part(id, "Never"))
            session.queueOperation(participant)

            val refused = assertThrows(IllegalStateException::class.java) { session.saveChanges() }
            assertEquals("The queued operation refuses this commit", refused.message)
        }

        assertTrue(participant.sawTheDocument, "the document was written, and then rolled back")
        assertFalse(store.querySession().use { it.checkExists<Part>(id) })
    }

    /** A participant writes rows the store knows nothing about, so "no documents and no events" is not an empty unit of work. */
    @Test
    fun a_queued_operation_is_sent_on_an_otherwise_empty_unit_of_work() {
        val participant = RecordingOperation()

        store.lightweightSession().use { session ->
            session.queueOperation(participant)
            assertTrue(session.pendingChanges.hasOutstandingWork())
            session.saveChanges()
        }

        assertEquals(1, participant.calls)
    }

    /** A session saved twice must not write a participant's rows twice. */
    @Test
    fun a_queued_operation_is_gone_once_its_commit_lands() {
        val participant = RecordingOperation()

        store.lightweightSession().use { session ->
            session.queueOperation(participant)
            session.saveChanges()

            session.store(Part(UUID.randomUUID(), "Second save"))
            session.saveChanges()
        }

        assertEquals(1, participant.calls)
    }

    /** The outbox shape: the before hook queues an operation, which joins this commit. */
    @Test
    fun an_operation_queued_from_a_save_listener_joins_the_same_commit() {
        val id = UUID.randomUUID()
        val participant = RecordingOperation(lookFor = id)
        val hooks = ArrayList<String>()
        var handed: DocumentSessionOperations? = null
        val listener = object : DocumentSaveListener {
            override fun beforeSaveChanges(session: DocumentSessionOperations) {
                hooks.add("before")
                handed = session
                (session as DocumentSession).queueOperation(participant)
            }

            override fun afterCommit(session: DocumentSessionOperations, commit: DocumentChangeSet) { hooks.add("after") }
        }

        store.lightweightSession().use { session ->
            session.addSaveListener(listener)
            session.store(Part(id, "Enveloped"))
            session.saveChanges()
            assertSame(session, handed, "the listener is handed the session itself, which is where an operation is queued")
        }

        assertEquals(1, participant.calls)
        assertTrue(participant.sawTheDocument)
        assertEquals(listOf("before", "after"), hooks)
    }
}
