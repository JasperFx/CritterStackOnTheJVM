package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StreamAction
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.test.TestDatabase
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.testing.OpaqueConnections
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

/** A document a [GapNote] refers to. */
class GapOwner(var id: UUID = UUID.randomUUID())

/** A document with a title no other may have and an owner that must be stored. */
class GapNote(var id: UUID = UUID.randomUUID(), var title: String = "", var ownerId: UUID? = null)

/** What the store's observer is told about sequences nobody read, and about tombstone writes. */
internal class SequenceReports : StoreObserver {
    val unfilled = ConcurrentLinkedQueue<Pair<Int, String?>>()
    val tombstoneFailures = ConcurrentLinkedQueue<Pair<Int, Throwable>>()

    override fun eventSequencesUnfilled(events: Int, sqlState: String?) {
        unfilled.add(events to sqlState)
    }

    override fun tombstoneWriteFailed(tombstones: Int, failure: Throwable) {
        tombstoneFailures.add(tombstones to failure)
    }
}

/**
 * The save the server refuses in a statement behind its append (#43, #54), once for each kind of refusal. The append
 * ran, so it drew its sequences, and the rollback does not give them back; pgJDBC hands over no answer of a round trip
 * that failed. What is left depends on the connection, and there is a class for each:
 *
 * - [EventRefusedSequenceTests]: the store reads the answers itself, knows the numbers, and fills them with tombstones,
 *   as Marten 10.7.0 does;
 * - [EventUnfilledSequenceTests]: on a connection that does not unwrap to the driver's, the numbers are not known, and
 *   **there is never a tombstone for a guessed one.** They stay unfilled and the store's observer is told how many
 *   (`eventSequencesUnfilled`), with the SQLSTATE and no data.
 *
 * `RefusedSaveInteropTests` runs the same refusals on Marten.
 */
abstract class RefusedBehindTheAppend protected constructor(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    internal val rows = TestRows({ TestDatabase.current().dataSource() }, { schemaName })
    internal val reports = SequenceReports()

    protected fun configure(): DocumentStore = storeOptions { options ->
        options.observer(reports)
        options.document(GapOwner::class.java) { }
        options.document(GapNote::class.java) { it.uniqueIndex("title").foreignKey("ownerId", GapOwner::class.java) }
    }

    protected fun lastValue(): Long = rows.select("last_value", "mt_events_sequence")[0][0] as Long

    protected fun lastSequence(): Long = rows.select("coalesce(max(seq_id), 0)", "mt_events")[0][0] as Long

    protected fun tombstones(): List<Long> = rows.select("seq_id", "mt_events", "where type = ? order by seq_id", "tombstone").map { it[0] as Long }

    /** A stream of two events. */
    protected fun storedStream(store: DocumentStore): UUID {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(streamId, AEvent(), BEvent())
            session.saveChanges()
        }
        return streamId
    }

    /** What the refusal, [sqlState], leaves of the two numbers behind [stored] that [action]'s events drew. */
    protected abstract fun assertLeft(store: DocumentStore, action: StreamAction, stored: Long, sqlState: String)

    /**
     * Saves [refused] behind an append of two events to a stored stream, and holds what every kind of refusal leaves:
     * the stream where it was, and the next append behind the two numbers.
     */
    private fun refuse(store: DocumentStore, streamId: UUID, sqlState: String, refused: (DocumentSession) -> Unit): Exception {
        val stored = lastSequence()
        assertEquals(stored, lastValue())
        val failure: Exception
        store.lightweightSession().use { session ->
            val action = session.events.append(streamId, CEvent(), CEvent())
            refused(session)
            failure = assertThrows(Exception::class.java) { session.saveChanges() }
            assertTrue(store.tombstones.awaitPending())
            assertEquals(0, reports.tombstoneFailures.size)
            assertEquals(stored + 2, lastValue(), "the append drew two sequences")
            assertLeft(store, action, stored, sqlState)
        }
        assertEquals(2L, rows.streamVersion(streamId), "the stream is where it was")

        val told = reports.unfilled.size
        store.lightweightSession().use { session ->
            session.events.append(streamId, DEvent())
            session.saveChanges()
        }
        assertEquals(listOf<Any?>(stored + 3, 3L), rows.select("seq_id, version", "mt_events", "where type = ?", "d_event").single(),
            "the next append is behind the two numbers, at the stream's next version")
        assertEquals(told, reports.unfilled.size, "a save that succeeds tells nothing")
        return failure
    }

    @Test
    fun a_later_streams_refusal_by_the_function() {
        val store = configure()
        val streamId = storedStream(store)
        val other = storedStream(store)
        // refused before it draws anything: the function checks the version first
        val failure = refuse(store, streamId, "MT003") { it.events.appendExpectingVersion(other, 7, CEvent()) }
        assertEquals(other, (failure as EventStreamUnexpectedMaxEventIdException).id())
        assertEquals(2L, rows.streamVersion(other))
    }

    @Test
    fun a_later_start_of_a_stored_stream() {
        val store = configure()
        val streamId = storedStream(store)
        // the default mode's start is refused by the function, a Quick start by the streams' key
        val failure = refuse(store, streamId, if (quick) "23505" else "MT003") { it.events.startStream(streamId, AEvent()) }
        assertEquals(streamId, (failure as ExistingStreamIdCollisionException).id())
    }

    @Test
    fun a_unique_index_that_refuses_a_document() {
        val store = configure()
        val streamId = storedStream(store)
        store.lightweightSession().use { it.store(GapNote(title = "taken")); it.saveChanges() }
        assertInstanceOf(DocumentAlreadyExistsException::class.java, refuse(store, streamId, "23505") { it.store(GapNote(title = "taken")) })
    }

    @Test
    fun a_foreign_key_that_refuses_a_document() {
        val store = configure()
        val streamId = storedStream(store)
        assertInstanceOf(CommandException::class.java, refuse(store, streamId, "23503") { it.store(GapNote(title = "orphan", ownerId = UUID.randomUUID())) })
    }

    @Test
    fun queued_sql_the_server_refuses() {
        val store = configure()
        val streamId = storedStream(store)
        assertInstanceOf(CommandException::class.java, refuse(store, streamId, "22012") { it.queueSqlCommand("select 1 / 0") })
    }

    @Test
    fun a_statement_that_runs_out_of_time() {
        val store = storeOptions { it.observer(reports).commandTimeout(Duration.ofMillis(700)) }
        val streamId = storedStream(store)
        refuse(store, streamId, "57014") { it.queueSqlCommand("select pg_sleep(20)") }
    }

    /** The session keeps its transaction from the append's lock to the save. */
    @Test
    fun a_refusal_in_a_transaction_the_session_holds() {
        val store = configure()
        val streamId = storedStream(store)
        val stored = lastSequence()
        store.lightweightSession().use { session ->
            val action = session.events.appendExclusive(streamId, CEvent(), CEvent())
            session.queueSqlCommand("select 1 / 0")
            assertThrows(CommandException::class.java) { session.saveChanges() }
            assertTrue(store.tombstones.awaitPending())
            assertLeft(store, action, stored, "22012")
        }
        assertEquals(2L, rows.streamVersion(streamId))
    }

    @Test
    fun a_refusal_by_the_function_ahead_of_every_other_append_draws_nothing_and_tells_nothing() {
        val store = configure()
        val streamId = storedStream(store)
        val other = storedStream(store)

        // the one stream of a save, at another version than expected: the loser of an optimistic append
        store.lightweightSession().use { session ->
            session.events.appendExpectingVersion(streamId, 9, CEvent())
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        }
        // a start of a stored stream
        store.lightweightSession().use { session ->
            session.events.startStream(streamId, AEvent(), BEvent())
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }
        // the first of two streams is the refused one: the server runs nothing behind it
        store.lightweightSession().use { session ->
            session.events.appendExpectingVersion(streamId, 9, CEvent())
            session.events.append(other, CEvent(), CEvent())
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        }

        assertTrue(store.tombstones.awaitPending())
        assertTrue(reports.unfilled.isEmpty(), "nothing was drawn, so nothing is told: ${reports.unfilled}")
        assertEquals(4L, lastValue())
        assertEquals(4L, lastSequence())
    }

    @Test
    fun a_save_whose_sequences_were_read_tells_nothing_of_unfilled_ones() {
        val store = configure()
        val streamId = storedStream(store)

        store.lightweightSession().use { session ->
            session.events.append(streamId, CEvent(), CEvent())
            session.queueOperation(FailingOperation())
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
        }

        assertTrue(store.tombstones.awaitPending())
        assertTrue(reports.unfilled.isEmpty())
        assertEquals(listOf(3L, 4L), tombstones())
    }
}

/** On a connection that does not unwrap to the driver's, in the JVM's default append mode, `QuickWithServerTimestamps`: the gap, and the observer's call. */
class EventUnfilledSequenceTests : UnfilledSequences("events_unfilled_sequences", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The same under the `Quick` append mode, in `events_unfilled_sequences_quick`. */
class QuickEventUnfilledSequenceTests : UnfilledSequences("events_unfilled_sequences_quick", EventAppendMode.QUICK)

abstract class UnfilledSequences internal constructor(schema: String, mode: EventAppendMode) : RefusedBehindTheAppend(schema, mode) {
    override fun dataSource(): DataSource = OpaqueConnections(super.dataSource())

    override fun assertLeft(store: DocumentStore, action: StreamAction, stored: Long, sqlState: String) {
        assertEquals(listOf(0L, 0L), action.events().map { it.sequence() }, "no answer of the round trip reached the session")
        assertEquals(listOf(2 to sqlState), reports.unfilled.toList(), "the observer is told the count and the SQLSTATE")
        assertEquals(stored, lastSequence(), "no row holds the numbers")
        assertEquals(emptyList<Long>(), tombstones(), "no tombstone for a number nobody read")
        assertEquals(0L, rows.select("count(*)", "mt_streams", "where version = 0")[0][0], "and no tombstone stream")
        assertEquals(0, store.sequenceAnswers.handled)
    }

    /** The same events, refused once on reading their answers and then by the server. */
    @Test
    fun the_numbers_of_the_save_before_are_not_taken_for_the_ones_nobody_read() {
        val store = configure()
        store.lightweightSession().use { session ->
            val action = session.events.startStream(UUID.randomUUID(), AEvent(), BEvent())
            session.queueOperation(FailingOperation(times = 1))
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
            assertEquals(listOf(1L, 2L), action.events().map { it.sequence() })
            assertTrue(store.tombstones.awaitPending())

            session.queueSqlCommand("select 1 / 0")
            assertThrows(CommandException::class.java) { session.saveChanges() }
            assertEquals(listOf(0L, 0L), action.events().map { it.sequence() })
        }
        assertTrue(store.tombstones.awaitPending())
        assertEquals(4L, lastValue(), "the second save drew two more")
        assertEquals(listOf(1L, 2L), tombstones(), "and nothing was written for them")
        assertEquals(listOf<Pair<Int, String?>>(2 to "22012"), reports.unfilled.toList())
    }
}

/** On the driver's connections, in the default append mode: a tombstone at each number. */
class EventRefusedSequenceTests : FilledSequences("events_refused_sequences", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The same under the `Quick` append mode, in `events_refused_sequences_quick`. */
class QuickEventRefusedSequenceTests : FilledSequences("events_refused_sequences_quick", EventAppendMode.QUICK)

abstract class FilledSequences internal constructor(schema: String, mode: EventAppendMode) : RefusedBehindTheAppend(schema, mode) {
    override fun assertLeft(store: DocumentStore, action: StreamAction, stored: Long, sqlState: String) {
        assertEquals(listOf(stored + 1, stored + 2), action.events().map { it.sequence() }, "the session knows the numbers its append drew")
        assertEquals(listOf(stored + 1, stored + 2), tombstones(), "and a tombstone holds each")
        assertEquals(emptyList<Pair<Int, String?>>(), reports.unfilled.toList(), "nothing is left unfilled")
    }

    /** Two pages, of 500 statements at most, and the refusal at the end of the second. */
    @Test
    fun a_refusal_on_a_later_page_and_every_append_of_both_known() {
        val store = configure()
        val streams = List(520) { UUID.randomUUID() }
        store.lightweightSession().use { s -> streams.forEach { s.events.startStream(it, AEvent()) }; s.saveChanges() }
        val handled = store.sequenceAnswers.handled
        store.lightweightSession().use { session ->
            streams.forEach { session.events.append(it, CEvent()) }
            session.queueSqlCommand("select 1 / 0")
            assertThrows(CommandException::class.java) { session.saveChanges() }
        }
        assertTrue(store.tombstones.awaitPending())
        assertEquals(handled + 2, store.sequenceAnswers.handled)
        assertEquals((521L..1040L).toList(), tombstones())
        assertTrue(reports.unfilled.isEmpty())
    }
}
