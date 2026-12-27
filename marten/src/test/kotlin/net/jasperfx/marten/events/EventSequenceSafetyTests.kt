package net.jasperfx.marten.events

import net.jasperfx.events.DcbConcurrencyException
import net.jasperfx.events.Event
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.StreamAction
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionHandler
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.AssignmentSubmitted
import net.jasperfx.marten.compliance.StudentCourseEnrollment
import net.jasperfx.marten.compliance.StudentDropped
import net.jasperfx.marten.compliance.StudentEnrolled
import net.jasperfx.marten.compliance.StudentId
import net.jasperfx.marten.test.TestDatabase
import net.jasperfx.weasel.CallerOwnedTransaction
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.PagingOptions
import net.jasperfx.weasel.UnitOfWork
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.random.Random

/**
 * Never a tombstone for a number that is not the failed save's own (#54): the numbers a store keeps from a refused round
 * trip, with many savers, with attempts the retry rules replace, with a commit nobody knows the outcome of, and with
 * connections that die. In `events_sequence_safety` and, under the `Quick` append mode, `events_sequence_safety_quick`.
 *
 * Every number drawn from the sequence is, in the end, one of three things: a live event, a tombstone, or a hole the
 * store's observer was told of.
 */
abstract class EventSequenceSafetyTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ TestDatabase.current().dataSource() }, { schemaName })
    private val reports = SequenceReports()

    private fun settings(options: StoreOptions.Builder) {
        options.observer(reports)
        options.document(GapOwner::class.java) { }
        options.document(GapNote::class.java) { it.uniqueIndex("title").foreignKey("ownerId", GapOwner::class.java) }
        options.events { events ->
            events.addEventTypes(listOf(StudentEnrolled::class.java, AssignmentSubmitted::class.java, StudentDropped::class.java))
            events.registerTagType(StudentId::class.java, "student")
        }
    }

    private fun configure(source: DataSource? = null): DocumentStore {
        val store = storeOptions { settings(it) }
        store.lightweightSession().use { it.store(GapNote(title = "taken")); it.events.startStream(UUID.randomUUID(), AEvent()); it.saveChanges() }
        DeadlockVictim.create(rows)
        return if (source == null) store else over(source)
    }

    /** Another store on the schema, as another process has one. */
    private fun over(source: DataSource): DocumentStore =
        resources.add(inThisMode(StoreOptions.builder(source).databaseSchemaName(schemaName).also(::settings)).buildStore())

    private fun stored(store: DocumentStore): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use { it.events.startStream(id, AEvent(), BEvent()); it.saveChanges() }
    }

    private fun trySave(session: DocumentSession): Exception? = try { session.saveChanges(); null } catch (e: Exception) { e }

    private fun sequences(rest: String): List<Long> = rows.select("seq_id", "mt_events", "$rest order by seq_id").map { it[0] as Long }
    private fun live() = sequences("where type <> 'tombstone'")
    private fun tombstones() = sequences("where type = 'tombstone'")
    private fun lastValue() = rows.select("last_value", "mt_events_sequence")[0][0] as Long
    private fun holes(): List<Long> = sequences("").toHashSet().let { held -> (1..lastValue()).filterNot(held::contains) }

    private fun settle(vararg stores: DocumentStore) {
        stores.forEach { assertTrue(it.tombstones.awaitPending()) }
        assertEquals(emptyList<Pair<Int, Throwable>>(), reports.tombstoneFailures.toList())
    }

    private fun <T> inParallel(count: Int, body: (Int) -> T): List<T> = Executors.newVirtualThreadPerTaskExecutor().use { threads ->
        (0 until count).map { i -> threads.submit(Callable { body(i) }) }.map { it.get(120, TimeUnit.SECONDS) }
    }

    // ---- which page takes the handler ----

    /** Both sides of the rule of [SequenceAnswers], by what a save writes. */
    @Test
    fun a_page_takes_the_handler_when_something_stands_behind_its_first_append() {
        val store = configure()
        val one = stored(store)
        val two = stored(store)
        fun handledBy(save: (DocumentSession) -> Unit): Int {
            val before = store.sequenceAnswers.handled
            store.lightweightSession().use { save(it); it.saveChanges() }
            return store.sequenceAnswers.handled - before
        }
        // the append is the last statement, or there is none
        assertEquals(0, handledBy { it.events.append(one, CEvent()) })
        assertEquals(0, handledBy { it.events.append(one, *Array<Any>(40) { CEvent() }) })
        assertEquals(0, handledBy { it.events.appendOptimistic(one, CEvent()) })
        assertEquals(0, handledBy { it.store(GapNote(title = "a"), GapOwner()) })
        assertEquals(0, handledBy { it.queueSqlCommand("select 1") })
        assertEquals(0, handledBy { it.events.startStream(UUID.randomUUID(), AEvent()) })
        // something stands behind it
        assertEquals(1, handledBy { it.events.append(one, CEvent()); it.store(GapOwner()) })
        assertEquals(1, handledBy { it.events.append(one, CEvent()); it.events.append(two, CEvent()) })
        assertEquals(1, handledBy { it.events.append(one, CEvent()); it.queueSqlCommand("select 1") })
        assertEquals(1, handledBy { it.events.append(one, it.events.buildEvent(StudentDropped("x")).withTag(StudentId(one))) }, "a tag's version row")
        // a start of several events is one call of the function, and under Quick an insert for each
        assertEquals(if (quick) 1 else 0, handledBy { it.events.startStream(UUID.randomUUID(), AEvent(), BEvent()) })
    }

    @Test
    fun a_later_page_does_not_matter_to_the_page_of_the_append() {
        val store = configure()
        fun wants(maxOperations: Int, vararg behind: Int): List<Boolean> {
            val work = UnitOfWork(PagingOptions(maxOperations = maxOperations))
            for (append in behind) {
                if (append == 1) {
                    val stream = StreamAction.append(UUID.randomUUID(), Event.of(CEvent()).also { it.timestamp(Instant.now()) })
                    work.add(AppendEvents(store.events, stream, work))
                } else {
                    work.add(FailingOperation())
                }
            }
            work.build()
            return (0 until work.pageCount).map { store.sequenceAnswers.wants(work.page(it)) }
        }
        assertEquals(listOf(false), wants(10, 1))
        assertEquals(listOf(true), wants(10, 1, 0))
        assertEquals(listOf(true), wants(10, 1, 1))
        assertEquals(listOf(false), wants(10, 0, 1), "in front of it")
        assertEquals(listOf(false), wants(10, 0, 0))
        assertEquals(listOf(false, false), wants(1, 1, 0), "the second page is sent once the first is answered")
        assertEquals(listOf(false, true), wants(2, 0, 1, 1, 0))
        assertEquals(listOf(true, false), wants(2, 1, 0, 0, 1))
    }

    // ---- whose number is it ----

    /**
     * Savers of two stores on one schema; some saves are refused behind their appends and some attempts are replaced. A
     * tombstone at a number that was somebody else's would fail that somebody's save on the primary key.
     */
    @Test
    fun a_number_kept_from_a_refused_round_trip_is_never_another_saves() {
        val store = configure()
        val second = over(dataSource())
        val streams = List(8) { stored(store) }
        val saved = AtomicInteger()
        val known = ConcurrentLinkedQueue<Long>()
        val failures = ConcurrentLinkedQueue<String>()
        inParallel(16) { saver ->
            repeat(15) { round ->
                (if (saver % 2 == 0) store else second).lightweightSession().use { s ->
                    val first = s.events.append(streams[(saver + round) % 8], CEvent(), CEvent())
                    val started = s.events.startStream(UUID.randomUUID(), AEvent())
                    when (round % 5) {
                        0 -> s.store(GapNote(title = "taken"))
                        1 -> s.queueOperation(DeadlockVictim(rows, 40)) // the run's first calls: replaced, and some for good
                        2 -> s.queueSqlCommand("select 1 / 0")
                    }
                    val e = trySave(s)
                    val numbers = (first.events() + started.events()).map { it.sequence() }
                    if (e == null) saved.incrementAndGet() else {
                        known.addAll(numbers)
                        failures.add(generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().first().sqlState)
                    }
                }
            }
        }
        settle(store, second)

        assertEquals(setOf("22012", "23505", "40P01"), failures.toSet() + "40P01", "no save failed for another reason")
        assertEquals(96, failures.count { it != "40P01" }, "and every save that was to fail did")
        assertEquals(known.size, known.toSet().size, "no number is known to two saves")
        assertEquals(known.toSet(), tombstones().toSet(), "each number a failed save knows has its tombstone")
        assertTrue(live().none(known.toSet()::contains))
        val replaced = reports.unfilled.toList()
        assertTrue(replaced.isNotEmpty() && replaced.all { it == 3 to "40P01" }, "told of three numbers for each replaced attempt: $replaced")
        assertEquals(replaced.sumOf { it.first }, holes().size, "and of every hole")
        assertEquals(240, saved.get() + failures.size)
    }

    // ---- attempts that were replaced ----

    @Test
    fun a_save_that_succeeds_after_two_attempts_leaves_their_numbers_unfilled_and_tells_the_observer_of_each() {
        val store = configure()
        val one = stored(store)
        val before = lastValue()
        store.lightweightSession().use { s ->
            val action = s.events.append(one, CEvent(), CEvent())
            s.queueOperation(DeadlockVictim(rows, 2))
            s.saveChanges()
            assertEquals(listOf(before + 5, before + 6), action.events().map { it.sequence() }, "the numbers of the attempt that was stored")
        }
        settle(store)
        assertEquals(listOf(2 to "40P01", 2 to "40P01"), reports.unfilled.toList())
        assertEquals((before + 1..before + 4).toList(), holes(), "as on Marten")
        assertEquals(emptyList<Long>(), tombstones())
    }

    @Test
    fun a_save_whose_every_attempt_is_refused_fills_the_last_ones_numbers_and_tells_of_the_others() {
        val store = configure()
        val one = stored(store)
        val before = lastValue()
        store.lightweightSession().use { s ->
            val action = s.events.append(one, CEvent(), CEvent())
            s.queueOperation(DeadlockVictim(rows, 1000))
            assertNotNull(trySave(s))
            assertEquals(listOf(lastValue() - 1, lastValue()), action.events().map { it.sequence() })
        }
        settle(store)
        val attempts = ((lastValue() - before) / 2).toInt()
        assertTrue(attempts > 1)
        assertEquals(listOf(lastValue() - 1, lastValue()), tombstones())
        assertEquals(List(attempts - 1) { 2 to "40P01" }, reports.unfilled.toList())
        assertEquals((before + 1..lastValue() - 2).toList(), holes())
    }

    @Test
    fun a_session_that_saves_again_after_a_replaced_attempt_reports_it_once() {
        val store = configure()
        val one = stored(store)
        store.lightweightSession().use { s ->
            s.events.append(one, CEvent())
            s.queueOperation(DeadlockVictim(rows, 1))
            s.saveChanges()
            s.events.append(one, CEvent())
            s.queueSqlCommand("select 1 / 0")
            assertThrows(CommandException::class.java) { s.saveChanges() }
        }
        settle(store)
        assertEquals(listOf(1 to "40P01"), reports.unfilled.toList())
        assertEquals(1, tombstones().size)
    }

    // ---- a commit nobody knows the outcome of ----

    /** Commits, and tells the client that the connection was lost; [late], the server ends the commit some time after. */
    private class CommitsAndFails(private val inner: DataSource, private val late: Boolean) : DataSource by inner {
        @Volatile var armed = false
        private val threads = ConcurrentLinkedQueue<Thread>()
        fun await() = threads.forEach(Thread::join)

        override fun getConnection(): Connection {
            val target = inner.connection
            if (!armed) return target
            armed = false
            var lost = false
            return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
                when {
                    method.name == "commit" -> {
                        lost = true
                        if (late) threads.add(Thread.startVirtualThread { Thread.sleep(400); target.commit(); target.close() }) else target.commit()
                        throw SQLException("the connection was lost", "08006")
                    }
                    // the transaction is the server's to end now
                    lost && late && method.name in setOf("rollback", "close") -> null
                    else -> try { method.invoke(target, *(args ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
                }
            } as Connection
        }
    }

    @Test
    fun a_commit_that_reached_the_server_although_the_client_saw_it_fail_keeps_its_events() {
        for (late in listOf(false, true)) {
            val source = CommitsAndFails(dataSource(), late)
            val store = configure(source)
            val one = stored(store)
            store.lightweightSession().use { s ->
                s.events.append(one, CEvent(), CEvent())
                s.store(GapOwner())
                source.armed = true
                assertNotNull(trySave(s))
            }
            settle(store)
            source.await()
            assertEquals(5, live().size, "the events are stored")
            assertEquals(emptyList<Long>(), tombstones(), "and no tombstone took their place")
            assertEquals(emptyList<Long>(), holes())
        }
    }

    // ---- a connection that dies ----

    @Test
    fun a_connection_that_dies_behind_the_append_leaves_tombstones_or_holes_the_observer_knows() {
        val store = configure()
        val one = stored(store)
        val before = lastValue()
        repeat(6) {
            store.lightweightSession().use { s ->
                s.events.append(one, CEvent(), CEvent())
                s.queueSqlCommand("select pg_terminate_backend(pg_backend_pid())")
                assertNotNull(trySave(s))
            }
        }
        settle(store)
        assertTrue(lastValue() >= before + 12)
        assertEquals(3, live().size)
        assertEquals(reports.unfilled.sumOf { it.first }, holes().size)
        assertEquals(2L, rows.streamVersion(one))
    }

    // ---- saves that lose a race ----

    /** A lost boundary is refused by the store on reading its answer: it left no gap before #54, on any connection. */
    @Test
    fun contended_saves_leave_no_hole() {
        val store = configure()
        val streams = List(6) { stored(store) }
        val student = StudentId(UUID.randomUUID())
        fun contend(expected: Class<out Exception>, save: (DocumentSession, Int) -> Unit) {
            val lost = AtomicInteger()
            inParallel(8) { saver ->
                repeat(10) {
                    store.lightweightSession().use { s ->
                        save(s, saver)
                        trySave(s)?.let { e -> assertEquals(expected, e.javaClass, e.toString()); lost.incrementAndGet() }
                    }
                }
            }
            settle(store)
            assertTrue(lost.get() > 0)
            assertEquals(emptyList<Long>(), holes())
            assertEquals(emptyList<Pair<Int, String?>>(), reports.unfilled.toList())
        }
        contend(DcbConcurrencyException::class.java) { s, _ ->
            s.events.fetchForWritingByTags(StudentCourseEnrollment::class.java, EventTagQuery().or(student))
                .appendOne(s.events.buildEvent(AssignmentSubmitted("HW", 1)).withTag(student))
        }
        contend(EventStreamUnexpectedMaxEventIdException::class.java) { s, saver ->
            val first = Random.nextInt(6)
            s.events.appendOptimistic(streams[first], CEvent())
            s.events.appendOptimistic(streams[(first + 1 + saver % 5) % 6], CEvent())
        }
    }

    // ---- the command pipeline, and a transaction of the caller's ----

    @Test
    fun the_command_pipeline_keeps_the_answers_in_its_own_transaction_and_in_the_callers() {
        val store = configure()
        val one = stored(store)
        val before = lastValue()
        val handled = store.sequenceAnswers.handled
        val pipeline = CommandPipeline.builder(store).build()
        val refused = SessionHandler<UUID, Unit> { id, session ->
            session.events.append(id, CEvent(), CEvent())
            session.queueSqlCommand("select 1 / 0")
        }
        assertThrows(CommandException::class.java) { pipeline.execute(one, refused) }
        dataSource().connection.use { connection ->
            connection.autoCommit = false
            assertThrows(CommandException::class.java) { pipeline.execute(one, refused, CallerOwnedTransaction(connection)) }
            assertFalse(connection.isClosed)
            connection.rollback()
        }
        settle(store)
        assertEquals((before + 1..before + 4).toList(), tombstones())
        assertEquals(emptyList<Long>(), holes())
        assertEquals(handled + 2, store.sequenceAnswers.handled)
    }
}

/** In the JVM's default append mode, `QuickWithServerTimestamps`. */
class EventSequenceSafetyTests : EventSequenceSafetyTestsBase("events_sequence_safety", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The same under the `Quick` append mode. */
class QuickEventSequenceSafetyTests : EventSequenceSafetyTestsBase("events_sequence_safety_quick", EventAppendMode.QUICK)
