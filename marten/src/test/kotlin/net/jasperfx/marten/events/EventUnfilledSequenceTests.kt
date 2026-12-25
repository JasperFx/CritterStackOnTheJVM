package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.marten.DocumentStore
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.StoreObserver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/** A document a [GapNote] refers to. */
class GapOwner(var id: UUID = UUID.randomUUID())

/** A document with a title no other may have and an owner that must be stored. */
class GapNote(var id: UUID = UUID.randomUUID(), var title: String = "", var ownerId: UUID? = null)

/** What the store's observer is told about sequences nobody read, and about tombstone writes. */
private class SequenceReports : StoreObserver {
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
 * The failed save whose sequences the session never learns (#43), in the schema `events_unfilled_sequences`: the
 * server refuses a statement behind the append in the same round trip, and pgJDBC hands over no answer of a round
 * trip that failed. The append function ran, so it drew its sequences; the rollback does not give them back; and
 * the store, which does not know them, writes no tombstone: **never one for a guessed number.** The numbers stay
 * unfilled, and the store's observer is told how many (`eventSequencesUnfilled`), with the SQLSTATE and no data.
 *
 * This is where the JVM differs from Marten 10.7.0, which reads each statement's answer as it arrives (Npgsql), so
 * knows the numbers and fills them with tombstones (`EventUnfilledSequenceInteropTests` runs the same save on
 * both). Each test here holds the gap for one kind of refusal, until the node `tombstones-unknown-sequences`
 * closes it.
 */
abstract class EventUnfilledSequenceTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })
    private val reports = SequenceReports()

    private fun configure(): DocumentStore = storeOptions { options ->
        options.observer(reports)
        options.document(GapOwner::class.java) { }
        options.document(GapNote::class.java) { it.uniqueIndex("title").foreignKey("ownerId", GapOwner::class.java) }
    }

    private fun lastValue(): Long = rows.select("last_value", "mt_events_sequence")[0][0] as Long

    private fun lastSequence(): Long = rows.select("coalesce(max(seq_id), 0)", "mt_events")[0][0] as Long

    /** A stream of two events, so the sequence stands at 2 and has been called. */
    private fun storedStream(store: DocumentStore): UUID {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(streamId, AEvent(), BEvent())
            session.saveChanges()
        }
        return streamId
    }

    /**
     * What every kind of refusal leaves: the two numbers drawn and held by no row, no tombstone and no tombstone
     * stream, the stream where it was, the observer told once, and the next append one past the hole.
     */
    private fun assertTheGapIsHeld(store: DocumentStore, streamId: UUID, sqlState: String) {
        assertTrue(store.tombstones.awaitPending())
        assertEquals(0, reports.tombstoneFailures.size)
        assertEquals(listOf(2 to sqlState), reports.unfilled.toList(), "the observer is told the count and the SQLSTATE")
        assertEquals(4L, lastValue(), "the function drew two sequences")
        assertEquals(2L, lastSequence(), "and no row holds them")
        assertEquals(0L, rows.select("count(*)", "mt_events", "where type = ?", "tombstone")[0][0], "no tombstone for a number nobody read")
        assertEquals(1L, rows.count("mt_streams"), "and no tombstone stream")
        assertEquals(2L, rows.streamVersion(streamId))

        store.lightweightSession().use { session ->
            session.events.append(streamId, DEvent())
            session.saveChanges()
        }
        assertEquals(listOf<Any?>(5L, 3L), rows.select("seq_id, version", "mt_events", "where type = ?", "d_event").single(),
            "the next append is one past the hole, at the stream's next version")
        assertEquals(1, reports.unfilled.size, "a save that succeeds tells nothing")
    }

    @Test
    fun a_later_streams_refusal_by_the_function_leaves_the_earlier_streams_sequences_unfilled() {
        val store = configure()
        val streamId = storedStream(store)
        val other = storedStream(store)
        // the second stream took 3 and 4: start the count where the other tests have it
        assertEquals(4L, lastValue())

        store.lightweightSession().use { session ->
            val action = session.events.append(streamId, CEvent(), CEvent())
            // refused by the function (MT003), behind the first stream's append in the same round trip
            session.events.appendExpectingVersion(other, 7, CEvent())
            val ex = assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
            assertEquals(other, ex.id())
            assertEquals(listOf(0L, 0L), action.events().map { it.sequence() }, "no answer of the round trip reached the session")
        }

        assertTrue(store.tombstones.awaitPending())
        // the refused stream's one event drew nothing: the function checks the version before it draws
        assertEquals(listOf(2 to "MT003"), reports.unfilled.toList())
        assertEquals(6L, lastValue(), "the first stream's append drew two sequences")
        assertEquals(4L, lastSequence(), "and no row holds them")
        assertEquals(0L, rows.select("count(*)", "mt_events", "where type = ?", "tombstone")[0][0])
        assertEquals(2L, rows.count("mt_streams"))
        assertEquals(listOf<Long?>(2L, 2L), listOf(rows.streamVersion(streamId), rows.streamVersion(other)))
    }

    @Test
    fun a_later_start_of_a_stored_stream_leaves_the_earlier_streams_sequences_unfilled() {
        val store = configure()
        val streamId = storedStream(store)

        store.lightweightSession().use { session ->
            session.events.append(streamId, CEvent(), CEvent())
            session.events.startStream(streamId, AEvent())
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }

        // the default mode's start is refused by the function, a Quick start by the streams' key
        assertTheGapIsHeld(store, streamId, if (quick) "23505" else "MT003")
    }

    @Test
    fun a_unique_index_that_refuses_a_document_leaves_the_sequences_unfilled() {
        val store = configure()
        val streamId = storedStream(store)
        store.lightweightSession().use { it.store(GapNote(title = "taken")); it.saveChanges() }

        store.lightweightSession().use { session ->
            session.events.append(streamId, CEvent(), CEvent())
            session.store(GapNote(title = "taken"))
            assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
        }

        assertTheGapIsHeld(store, streamId, "23505")
    }

    @Test
    fun a_foreign_key_that_refuses_a_document_leaves_the_sequences_unfilled() {
        val store = configure()
        val streamId = storedStream(store)

        store.lightweightSession().use { session ->
            session.events.append(streamId, CEvent(), CEvent())
            session.store(GapNote(title = "orphan", ownerId = UUID.randomUUID()))
            assertThrows(CommandException::class.java) { session.saveChanges() }
        }

        assertTheGapIsHeld(store, streamId, "23503")
    }

    @Test
    fun queued_sql_the_server_refuses_leaves_the_sequences_unfilled() {
        val store = configure()
        val streamId = storedStream(store)

        store.lightweightSession().use { session ->
            session.events.append(streamId, CEvent(), CEvent())
            session.queueSqlCommand("select 1 / 0")
            assertThrows(CommandException::class.java) { session.saveChanges() }
        }

        assertTheGapIsHeld(store, streamId, "22012")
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
        assertEquals(listOf(listOf<Any?>(3L), listOf(4L)), rows.select("seq_id", "mt_events", "where type = ? order by seq_id", "tombstone"))
    }
}

/** In the JVM's default append mode, `QuickWithServerTimestamps`. */
class EventUnfilledSequenceTests : EventUnfilledSequenceTestsBase("events_unfilled_sequences", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The same tests under the `Quick` append mode, in `events_unfilled_sequences_quick`: the `Quick` rows of Marten's theories. */
class QuickEventUnfilledSequenceTests : EventUnfilledSequenceTestsBase("events_unfilled_sequences_quick", EventAppendMode.QUICK)
