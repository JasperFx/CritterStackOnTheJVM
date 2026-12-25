package net.jasperfx.marten.events

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.weasel.StoreObserver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * A data source that can hold back or fail the connections a tombstone write asks for, and no others: the write
 * runs on a thread of its own named [TombstoneWriter.THREAD_NAME], so the thread whose save failed is never touched.
 */
private class TombstoneControl(private val inner: DataSource) : DataSource by inner {
    /** How many of the next connections a tombstone write asks for are refused. */
    val failing = AtomicInteger()

    @Volatile var hold = false
    private val gate = CompletableFuture<Unit>()

    /** How many connections tombstone writes asked for: one per attempt. */
    val asked = AtomicInteger()

    fun openGate() {
        gate.complete(Unit)
    }

    override fun getConnection(): Connection {
        if (Thread.currentThread().name != TombstoneWriter.THREAD_NAME) return inner.connection
        asked.incrementAndGet()
        if (failing.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) throw SQLException(FAILURE)
        if (hold) {
            // Interruptible, as a wait for a pool's connection is
            try {
                gate.get()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw SQLException(INTERRUPTED, e)
            }
        }
        return inner.connection
    }

    companion object {
        const val FAILURE = "the tombstone write cannot reach the database"
        const val INTERRUPTED = "interrupted while waiting for a connection"
    }
}

/** What the store's observer is told about its tombstone writes. */
private class TombstoneFailures : StoreObserver {
    val seen = ConcurrentLinkedQueue<Pair<Int, Throwable>>()

    override fun tombstoneWriteFailed(tombstones: Int, failure: Throwable) {
        seen.add(tombstones to failure)
    }
}

/**
 * The background write of a failed save's tombstones (#43), in the schema `events_tombstones_background`: that the
 * store's close and its cleaners wait for a write in flight, that a write is attempted four times, and what
 * happens to one that fails for good or that a closed store is asked for. The JVM's own; Marten's rule for the
 * close is `EventGraph`'s disposal, which marten#6453 shows losing tombstones.
 *
 * Where a Marten test would override the write, these hold back or fail the write's connection ([TombstoneControl]).
 */
class EventTombstoneBackgroundTests : OneOffConfigurationsContext("events_tombstones_background") {
    private val rows = TestRows({ super.dataSource() }, { schemaName })
    private val control by lazy { TombstoneControl(super.dataSource()) }
    private val failures = TombstoneFailures()

    override fun dataSource(): DataSource = control

    private fun configure(commandTimeout: Duration? = null): DocumentStore = storeOptions { options ->
        options.observer(failures)
        if (commandTimeout != null) options.commandTimeout(commandTimeout)
    }

    private fun tombstoneCount(): Long = rows.select("count(*)", "mt_events", "where type = ?", "tombstone")[0][0] as Long

    /** A save of two events that fails on reading a later answer: its events carry the two sequences it drew. */
    private fun failASave(store: DocumentStore) {
        store.lightweightSession().use { session ->
            session.events.append(UUID.randomUUID(), AEvent(), BEvent())
            session.queueOperation(FailingOperation())
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
        }
    }

    private fun causes(failure: Throwable): List<Throwable> = generateSequence(failure) { it.cause }.toList()

    /** marten#6453: Marten's store can be disposed with tombstones still queued, and they are lost. */
    @Test
    fun a_queued_tombstone_is_written_before_close_returns() {
        val store = configure()
        store.storage.ensureEventStorageExists()
        control.hold = true
        failASave(store)
        assertEquals(1, store.tombstones.pending(), "the write is in flight, waiting for its connection")
        assertEquals(0L, tombstoneCount())

        val closing = Thread.ofVirtual().start { store.close() }
        assertFalse(closing.join(Duration.ofMillis(400)), "the close waits for the tombstone write")
        control.openGate()
        assertTrue(closing.join(Duration.ofSeconds(20)), "and returns once it is written")

        // read at once: nothing is still on its way
        assertEquals(2L, tombstoneCount())
        assertEquals(0, store.tombstones.pending(), "no thread of the store's outlives the close")
        assertTrue(failures.seen.isEmpty())
    }

    @Test
    fun close_interrupts_a_tombstone_write_that_is_stuck_and_returns_within_twice_the_command_timeout() {
        val store = configure(Duration.ofSeconds(1))
        store.storage.ensureEventStorageExists()
        control.hold = true
        failASave(store)
        assertEquals(1, store.tombstones.pending())

        val started = System.nanoTime()
        store.close()
        val seconds = (System.nanoTime() - started) / 1_000_000_000.0

        assertTrue(seconds >= 0.9, "the close waited the command timeout for the write: $seconds s")
        assertTrue(seconds < 3.0, "and no longer than twice that: $seconds s")
        assertEquals(0, store.tombstones.pending(), "no thread of the store's outlives the close")
        assertEquals(0L, tombstoneCount())
        // the write that was given up is told, with how many tombstones it was to write
        val (count, failure) = failures.seen.single()
        assertEquals(2, count)
        assertTrue(causes(failure).any { it is InterruptedException }, "it was interrupted: $failure")
    }

    @Test
    fun a_closed_store_writes_no_tombstone_and_tells_the_observer() {
        val store = configure()
        store.storage.ensureEventStorageExists()
        store.close()

        // a closed store's sessions go on working
        failASave(store)

        assertEquals(0, store.tombstones.pending(), "no thread starts behind a close")
        assertEquals(0, control.asked.get(), "and no connection was asked for")
        val (count, failure) = failures.seen.single()
        assertEquals(2, count)
        assertInstanceOf(IllegalStateException::class.java, failure)
        assertEquals(0L, tombstoneCount())
        // the two numbers stay unfilled
        assertEquals(2L, rows.select("last_value", "mt_events_sequence")[0][0])
        assertEquals(0L, rows.count("mt_events"))
    }

    @Test
    fun a_tombstone_write_that_fails_is_attempted_again_after_a_pause() {
        val store = configure()
        store.storage.ensureEventStorageExists()
        control.failing.set(2)

        failASave(store)
        assertTrue(store.tombstones.awaitPending())

        assertEquals(3, control.asked.get(), "two attempts failed and the third wrote them")
        assertEquals(2L, tombstoneCount())
        assertTrue(failures.seen.isEmpty(), "a write that got through in the end is no failure")
    }

    @Test
    fun a_tombstone_write_that_fails_four_times_is_given_up_and_told_to_the_observer() {
        val store = configure()
        store.storage.ensureEventStorageExists()
        control.failing.set(Int.MAX_VALUE)

        // the save's own failure is what its caller sees, whatever becomes of the tombstones
        failASave(store)
        assertTrue(store.tombstones.awaitPending())

        assertEquals(4, control.asked.get(), "JasperFx's RetryBlock: once, and three more times")
        assertEquals(0L, tombstoneCount())
        val (count, failure) = failures.seen.single()
        assertEquals(2, count)
        assertTrue(causes(failure).any { it.message == TombstoneControl.FAILURE }, "what the data source threw: $failure")

        // and the store goes on: the next failed save's tombstones are written
        control.failing.set(0)
        failASave(store)
        assertTrue(store.tombstones.awaitPending())
        assertEquals(listOf(listOf<Any?>(3L), listOf(4L)), rows.select("seq_id", "mt_events", "where type = ? order by seq_id", "tombstone"))
        assertEquals(1, failures.seen.size)
    }

    /** marten#5688: a tombstone landing behind a wipe that restarts the sequence would sit on a number about to be handed out again. */
    @Test
    fun the_cleaners_wait_for_a_tombstone_write_in_flight() {
        val store = configure()
        store.storage.ensureEventStorageExists()
        control.hold = true
        failASave(store)
        assertEquals(1, store.tombstones.pending())

        val cleaning = Thread.ofVirtual().start { store.advanced.clean.deleteAllEventData() }
        assertFalse(cleaning.join(Duration.ofMillis(400)), "the wipe waits for the tombstone write")
        control.openGate()
        assertTrue(cleaning.join(Duration.ofSeconds(20)))

        assertEquals(0, store.tombstones.pending())
        assertEquals(0L, rows.count("mt_events"), "the tombstones were written and then wiped with the rest: none landed afterwards")
        assertEquals(0L, rows.count("mt_streams"))

        // the sequence starts again at 1, and the number is free
        store.lightweightSession().use { session ->
            session.events.append(UUID.randomUUID(), AEvent())
            session.saveChanges()
        }
        assertEquals(listOf(listOf<Any?>(1L, "a_event")), rows.select("seq_id, type", "mt_events"))
    }

    @Test
    fun the_failed_saves_of_many_threads_each_have_their_tombstones_when_the_store_closes() {
        val store = configure()
        store.storage.ensureEventStorageExists()

        // twelve at once: the test's data source opens a connection per save and per write
        val saves = (1..12).map { Thread.ofVirtual().start { failASave(store) } }
        for (save in saves) assertTrue(save.join(Duration.ofSeconds(60)))
        store.close()

        // read at once, with no wait: the close has waited for every write (Marten 10.7.0 loses some, marten#6453)
        assertEquals(24L, tombstoneCount())
        assertEquals(listOf<Any?>(24L, 24L), rows.select("count(distinct seq_id), max(seq_id)", "mt_events").single())
        assertEquals(24L, rows.select("last_value", "mt_events_sequence")[0][0])
        assertTrue(failures.seen.isEmpty())
        assertEquals(0, store.tombstones.pending())
    }
}
