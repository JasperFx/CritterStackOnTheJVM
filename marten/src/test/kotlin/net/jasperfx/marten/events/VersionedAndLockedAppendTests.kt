package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.ConcurrencyException
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.NonExistentStreamException
import net.jasperfx.events.StorageConstants
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamActionType
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.StreamLockedException
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.weasel.CommandException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.postgresql.core.TransactionState
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import javax.sql.DataSource

/** Marten's `Bug_673_multiple_version_assertions.WhateverEvent`. */
class WhateverEvent

/**
 * `appendOptimistic` and `appendExclusive` (#43), for one stream identity: Marten 10.7.0's
 * `append_events_with_optimistic_or_exclusive_locks.cs`, whose two classes hold the same tests for a Guid id and
 * for a string key. Ported by name, under the default append mode and under `Quick` (Marten's `qwst_*` and
 * `quick_*` profiles); the rest is the JVM's own. Where a Marten test
 * reads a stream's state (`FetchStreamStateAsync`) these read `mt_streams`: that call is the reads node's.
 */
abstract class AppendEventsOptimisticOrExclusiveTests(schema: String, private val identity: StreamIdentity, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun streamVersion(id: Any): Long? = rows.streamVersion(id)

    private fun theStore(): DocumentStore = storeOptions { options -> options.events { it.streamIdentity(identity) } }

    private fun newStream(): Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else UUID.randomUUID().toString()

    private fun DocumentSession.start(id: Any, vararg events: Any): StreamAction =
        if (id is UUID) this.events.startStream(id, *events) else this.events.startStream(id as String, *events)

    private fun DocumentSession.append(id: Any, vararg events: Any): StreamAction =
        if (id is UUID) this.events.append(id, *events) else this.events.append(id as String, *events)

    private fun DocumentSession.appendOptimistic(id: Any, vararg events: Any): StreamAction =
        if (id is UUID) this.events.appendOptimistic(id, *events) else this.events.appendOptimistic(id as String, *events)

    private fun DocumentSession.appendExclusive(id: Any, vararg events: Any): StreamAction =
        if (id is UUID) this.events.appendExclusive(id, *events) else this.events.appendExclusive(id as String, *events)

    private fun oneSecond(): SessionOptions = SessionOptions.builder().timeout(Duration.ofSeconds(1)).build()

    // =========== Marten: EventSourcingTests/append_events_with_optimistic_or_exclusive_locks.cs

    @Test
    fun append_optimistic_happy_path() {
        theStore()
        val streamId = newStream()
        session.start(streamId, AEvent(), BEvent())
        session.saveChanges()

        session.appendOptimistic(streamId, CEvent(), BEvent())
        session.saveChanges()

        assertEquals(4L, streamVersion(streamId))
    }

    @Test
    fun append_optimistic_sad_path_with_concurrency_issue() {
        val store = theStore()
        val streamId = newStream()
        session.start(streamId, AEvent(), BEvent())
        session.saveChanges()

        // Fetch the expected version
        session.appendOptimistic(streamId, CEvent(), BEvent())

        store.lightweightSession().use { other ->
            other.append(streamId, DEvent())
            other.saveChanges()
        }

        // Should fail a concurrency check
        assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        assertEquals(3L, streamVersion(streamId))
    }

    @Test
    fun append_exclusive_happy_path() {
        theStore()
        val streamId = newStream()
        session.start(streamId, AEvent(), BEvent())
        session.saveChanges()

        session.appendExclusive(streamId, CEvent(), BEvent())
        session.saveChanges()

        assertEquals(4L, streamVersion(streamId))
    }

    /** Marten's `MartenCommandException` with its hint of locked rows is weasel's `CommandException` over the driver's timeout. */
    @Test
    fun append_exclusive_sad_path_with_concurrency_issue() {
        val store = theStore()
        val streamId = newStream()
        session.start(streamId, AEvent(), BEvent())
        session.saveChanges()

        // Fetch the expected version
        session.appendExclusive(streamId, CEvent(), BEvent())

        store.lightweightSession(oneSecond()).use { other ->
            other.append(streamId, DEvent())
            assertThrows(CommandException::class.java) { other.saveChanges() }
        }
        assertEquals(2L, streamVersion(streamId))
    }

    @Test
    fun append_exclusive_sad_path_with_concurrency_issue_2() {
        val store = theStore()
        val streamId = newStream()
        session.start(streamId, AEvent(), BEvent())
        session.saveChanges()

        // Fetch the expected version
        session.appendExclusive(streamId, CEvent(), BEvent())

        store.lightweightSession(oneSecond()).use { other ->
            val refused = assertThrows(StreamLockedException::class.java) { other.appendExclusive(streamId, DEvent()) }
            assertEquals(streamId, refused.streamId())
        }
    }

    // =========== the JVM's own: what the calls read and refuse

    @Test
    fun append_optimistic_to_a_stream_that_is_not_stored_is_refused_at_the_call_and_queues_nothing() {
        theStore()
        val streamId = newStream()

        val refused = assertThrows(NonExistentStreamException::class.java) { session.appendOptimistic(streamId, AEvent()) }

        assertEquals(streamId, refused.id())
        assertTrue(refused.message!!.contains("nonexistent event stream '$streamId'"), refused.message)
        assertTrue(session.pendingChanges.streams().isEmpty())
        assertFalse(session.pendingChanges.hasOutstandingWork())
    }

    @Test
    fun append_exclusive_to_a_stream_that_is_not_stored_is_refused_at_the_call_and_queues_nothing() {
        theStore()
        val streamId = newStream()

        val refused = assertThrows(NonExistentStreamException::class.java) { session.appendExclusive(streamId, AEvent()) }

        assertEquals(streamId, refused.id())
        assertTrue(session.pendingChanges.streams().isEmpty())
    }

    @Test
    fun the_action_of_an_optimistic_append_expects_the_version_read_at_the_call() {
        theStore()
        val streamId = newStream()
        session.start(streamId, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        val action = session.appendOptimistic(streamId, DEvent())

        assertEquals(StreamActionType.APPEND, action.actionType())
        assertEquals(3L, action.expectedVersionOnServer())
        assertSame(action, session.pendingChanges.streams().single())
    }

    @Test
    fun a_second_optimistic_append_in_the_session_joins_the_first_and_expects_the_version_read_last() {
        val store = theStore()
        val streamId = newStream()
        session.start(streamId, AEvent())
        session.saveChanges()

        val first = session.appendOptimistic(streamId, BEvent())
        store.lightweightSession().use { other ->
            other.append(streamId, CEvent())
            other.saveChanges()
        }
        // as in Marten: the second call reads the version again and sets it on the action both share
        val second = session.appendOptimistic(streamId, DEvent())

        assertSame(first, second)
        assertEquals(2L, second.expectedVersionOnServer())
        session.saveChanges()
        assertEquals(4L, streamVersion(streamId))
    }

    // =========== the JVM's own: the lock of an exclusive append

    @Test
    fun an_exclusive_append_holds_the_streams_row_until_the_save() {
        val store = theStore()
        val streamId = newStream()
        session.start(streamId, AEvent(), BEvent())
        session.saveChanges()

        session.appendExclusive(streamId, CEvent())

        // a plain append from another session waits for the row, and is written after the holder's save
        val waiting = CompletableFuture.supplyAsync {
            store.lightweightSession().use { other ->
                other.append(streamId, DEvent())
                other.saveChanges()
            }
            true
        }
        Thread.sleep(300)
        assertFalse(waiting.isDone, "the append has to wait for the lock the exclusive append took")

        session.saveChanges()
        assertTrue(waiting.get(10, TimeUnit.SECONDS))
        assertEquals(4L, streamVersion(streamId))
        val events = session.events.let { if (streamId is UUID) it.fetchStream(streamId) else it.fetchStream(streamId as String) }
        assertEquals(listOf(CEvent::class.java, DEvent::class.java), events.takeLast(2).map { it.data()!!.javaClass })
    }

    /** The lead's condition: `close()` releases the lock and returns the connection, proved with a second session. */
    @Test
    fun closing_the_session_gives_up_the_lock_of_an_exclusive_append() {
        val store = theStore()
        val streamId = newStream()
        session.start(streamId, AEvent(), BEvent())
        session.saveChanges()
        val returned = ReturnedConnections(dataSource())
        val holding = resources.add(inThisMode(StoreOptions.builder(returned).databaseSchemaName(schemaName))
            .events { it.streamIdentity(identity) }.buildStore())
        returned.states.clear()

        holding.lightweightSession().use { holder ->
            holder.appendExclusive(streamId, CEvent())
            assertEquals(1, returned.out(), "the session keeps the connection of its exclusive append")
        }
        assertEquals(0, returned.out())
        assertEquals(TransactionState.IDLE, returned.states.last())

        // nothing was written, and the next writer takes the lock at once
        store.lightweightSession(oneSecond()).use { next ->
            assertEquals(2L, next.appendExclusive(streamId, DEvent()).expectedVersionOnServer())
            next.saveChanges()
        }
        assertEquals(3L, streamVersion(streamId))
    }

    /**
     * The lead's condition: a writer that waits out its command timeout is refused with `StreamLockedException`,
     * and the connection it waited on is clean when the session gives it back (see [ReturnedConnections]).
     */
    @Test
    fun a_writer_that_waits_out_its_command_timeout_is_refused_and_leaves_its_connection_clean() {
        val store = theStore()
        val streamId = newStream()
        session.start(streamId, AEvent(), BEvent())
        session.saveChanges()
        val returned = ReturnedConnections(dataSource())
        val waiting = resources.add(inThisMode(StoreOptions.builder(returned).databaseSchemaName(schemaName))
            .events { it.streamIdentity(identity) }.buildStore())

        store.lightweightSession().use { holder ->
            holder.appendExclusive(streamId, CEvent())

            waiting.lightweightSession(oneSecond()).use { blocked ->
                assertThrows(StreamLockedException::class.java) { blocked.appendExclusive(streamId, DEvent()) }
                returned.states.clear()
                assertEquals(1, returned.out(), "the refused session still has its connection, with its failed transaction")
                assertTrue(blocked.pendingChanges.streams().isEmpty(), "the refused call queued nothing")
            }
            assertEquals(listOf(TransactionState.IDLE), returned.states.toList(),
                "the refused session rolled its failed transaction back before it gave the connection back")
            assertEquals(0, returned.out())
        }

        // once the holder has closed without saving, the writer that was refused takes the lock and writes
        waiting.lightweightSession(oneSecond()).use { next ->
            next.appendExclusive(streamId, DEvent())
            next.saveChanges()
        }
        assertEquals(3L, streamVersion(streamId))
    }
}

class AppendEventsOptimisticOrExclusiveWithGuidIdentityTests :
    AppendEventsOptimisticOrExclusiveTests("events_append_locks", StreamIdentity.AS_GUID, EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class AppendEventsOptimisticOrExclusiveWithStringIdentityTests :
    AppendEventsOptimisticOrExclusiveTests("events_append_locks_string", StreamIdentity.AS_STRING, EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** Marten's `quick_guid` profile: the same tests under the `Quick` append mode. */
class QuickAppendEventsOptimisticOrExclusiveWithGuidIdentityTests :
    AppendEventsOptimisticOrExclusiveTests("events_append_locks_quick", StreamIdentity.AS_GUID, EventAppendMode.QUICK)

/** Marten's `quick_string` profile. */
class QuickAppendEventsOptimisticOrExclusiveWithStringIdentityTests :
    AppendEventsOptimisticOrExclusiveTests("events_append_locks_string_quick", StreamIdentity.AS_STRING, EventAppendMode.QUICK)

/**
 * An append refused for an expected version below its events leaves the session as it was (#43), in the schemas
 * `events_append_refused_version` and `events_append_refused_version_string`.
 *
 * **A difference from Marten 10.7.0, by the lead's call on a measurement.** JasperFx's `expectedStartingVersion`
 * runs once the events are on the action, so on Marten the refused call's events stay in the session with no
 * expected version and the next `SaveChangesAsync` stores them unchecked (measured in the three append modes, for
 * both identities; `EventLockedAppendInteropTests` pins Marten's result). The JVM checks first. The four
 * scenarios are the measurement's; the last two tests hold that an accepted call gets JasperFx's answer.
 */
abstract class RefusedExpectedVersionTests(schema: String, private val identity: StreamIdentity) : OneOffConfigurationsContext(schema) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun theStore(): DocumentStore = storeOptions { options -> options.events { it.streamIdentity(identity) } }

    private fun newStream(): Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else "trip-" + UUID.randomUUID()

    private fun DocumentSession.append(id: Any, vararg events: Any): StreamAction =
        if (id is UUID) this.events.append(id, *events) else this.events.append(id as String, *events)

    private fun DocumentSession.expecting(id: Any, version: Long, vararg events: Any): StreamAction =
        if (id is UUID) this.events.appendExpectingVersion(id, version, *events)
        else this.events.appendExpectingVersion(id as String, version, *events)

    private fun DocumentSession.expectingAll(id: Any, version: Long, events: List<Any>): StreamAction =
        if (id is UUID) this.events.appendExpectingVersion(id, version, events)
        else this.events.appendExpectingVersion(id as String, version, events)

    /** A stream at version 2. */
    private fun storedStream(store: DocumentStore): Any {
        val stream = newStream()
        store.lightweightSession().use {
            it.append(stream, Written(1), Written(2))
            it.saveChanges()
        }
        return stream
    }

    /** The stream's version and the versions of its events, as stored. */
    private fun stored(stream: Any): Pair<Long?, List<Any?>> =
        rows.streamVersion(stream) to rows.select("version", "mt_events", "where stream_id = ? order by version", stream).map { it[0] }

    private fun refused(call: () -> Unit) {
        val refused = assertThrows(IllegalArgumentException::class.java) { call() }
        assertEquals("The expected version cannot be less than the number of events being appended", refused.message)
    }

    @Test
    fun a_version_below_the_events_of_the_call_leaves_nothing_in_the_session_and_a_later_save_writes_nothing() {
        val store = theStore()
        val stream = storedStream(store)
        store.lightweightSession().use { session ->
            refused { session.expecting(stream, 1, Written(3), Written(4)) }
            assertTrue(session.pendingChanges.streams().isEmpty())
            session.saveChanges()
        }
        assertEquals(2L to listOf<Any?>(1L, 2L), stored(stream))
    }

    @Test
    fun the_events_as_a_collection_are_refused_the_same_way() {
        val store = theStore()
        val stream = storedStream(store)
        store.lightweightSession().use { session ->
            refused { session.expectingAll(stream, 1, listOf(Written(3), Written(4))) }
            assertTrue(session.pendingChanges.streams().isEmpty())
            session.saveChanges()
        }
        assertEquals(2L to listOf<Any?>(1L, 2L), stored(stream))
    }

    @Test
    fun an_earlier_plain_append_in_the_session_stays_pending_and_is_saved_without_the_refused_event() {
        val store = theStore()
        val stream = storedStream(store)
        store.lightweightSession().use { session ->
            session.append(stream, Written(3))
            refused { session.expecting(stream, 1, Written(4)) }

            val action = session.pendingChanges.streams().single()
            assertEquals(listOf(3), action.events().map { (it.data() as Written).writer })
            assertNull(action.expectedVersionOnServer())
            session.saveChanges()
        }
        assertEquals(3L to listOf<Any?>(1L, 2L, 3L), stored(stream))
    }

    @Test
    fun a_stream_that_is_not_stored_is_not_started_by_the_refused_call() {
        val store = theStore()
        storedStream(store) // another stream, so the event tables are there to read whichever test runs first
        val stream = newStream()
        store.lightweightSession().use { session ->
            refused { session.expecting(stream, 1, Written(1), Written(2)) }
            assertTrue(session.pendingChanges.streams().isEmpty())
            session.saveChanges()
        }
        assertEquals(null to emptyList<Any?>(), stored(stream))
    }

    @Test
    fun a_negative_version_leaves_nothing_in_the_session() {
        val store = theStore()
        val stream = storedStream(store)
        store.lightweightSession().use { session ->
            refused { session.expecting(stream, -1, Written(3)) }
            assertTrue(session.pendingChanges.streams().isEmpty())
            session.saveChanges()
        }
        assertEquals(2L to listOf<Any?>(1L, 2L), stored(stream))
    }

    @Test
    fun a_refused_call_registers_no_event_type() {
        val store = theStore()
        val stream = storedStream(store)
        store.lightweightSession().use { session ->
            refused { session.expecting(stream, 0, RaceStarted("never")) }
            assertTrue(session.pendingChanges.streams().isEmpty())
        }
        assertFalse(store.events.registry.isEventTypeRegistered(RaceStarted::class.java))
    }

    @Test
    fun an_accepted_call_names_the_version_less_the_pending_events_and_its_own() {
        val store = theStore()
        val stream = storedStream(store)
        store.lightweightSession().use { session ->
            session.append(stream, Written(3))
            val action = session.expecting(stream, 5, Written(4), Written(5))
            assertEquals(2L, action.expectedVersionOnServer(), "5, less the pending event and the two of this call")
            assertEquals(3, action.events().size)
            session.saveChanges()
        }
        assertEquals(5L to listOf<Any?>(1L, 2L, 3L, 4L, 5L), stored(stream))
    }

    @Test
    fun a_version_equal_to_the_events_of_the_call_is_accepted_and_starts_the_stream() {
        val store = theStore()
        val stream = newStream()
        store.lightweightSession().use { session ->
            val action = session.expecting(stream, 2, Written(1), Written(2))
            assertEquals(0L, action.expectedVersionOnServer())
            session.saveChanges()
        }
        assertEquals(2L to listOf<Any?>(1L, 2L), stored(stream))
    }
}

class RefusedExpectedVersionWithGuidIdentityTests :
    RefusedExpectedVersionTests("events_append_refused_version", StreamIdentity.AS_GUID)

class RefusedExpectedVersionWithStringIdentityTests :
    RefusedExpectedVersionTests("events_append_refused_version_string", StreamIdentity.AS_STRING)

/**
 * An append that names the version the stream is to be at afterwards (#43), in the schema
 * `events_append_expected_version`. Ported from Marten 10.7.0 by name, each under the file it is from.
 *
 * Three of Marten's tests in `asserting_on_expected_event_version_on_append.cs` switch to the Rich append mode,
 * with the remark that an expected version on a stream that is not stored is a Rich-only pattern. The JVM has no
 * Rich mode and runs them on the default one, where `mt_quick_append_events` reads a missing stream as version 0.
 */
class AssertingOnExpectedEventVersionOnAppendTests : OneOffConfigurationsContext("events_append_expected_version") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun streamVersion(id: Any): Long? = rows.streamVersion(id)

    private fun stringStore(): DocumentStore = storeOptions { options -> options.events { it.streamIdentity(StreamIdentity.AS_STRING) } }

    private val joined get() = MembersJoined(members = listOf("Rand", "Matt", "Perrin", "Thom"))
    private val departed get() = MembersDeparted(members = listOf("Thom"))

    // =========== Marten: EventSourcingTests/asserting_on_expected_event_version_on_append.cs

    @Test
    fun should_check_max_event_id_on_append() {
        val stream = session.events.startNewStream(Quest::class.java, joined).id()
        session.events.appendExpectingVersion(stream, 2, departed)
        session.saveChanges()

        assertEquals(2L, streamVersion(stream))
    }

    @Test
    fun should_not_append_events_when_unexpected_max_version() {
        val stream = session.events.startNewStream(Quest::class.java, joined).id()
        session.saveChanges()

        session.events.appendExpectingVersion(stream, 2, departed)

        store.lightweightSession().use { other ->
            other.events.append(stream, MembersJoined(members = listOf("Egwene")), MembersDeparted(members = listOf("Perrin")))
            other.saveChanges()
        }

        assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        assertEquals(3L, streamVersion(stream))
    }

    @Test
    fun should_check_max_event_id_on_append_with_string_identifier() {
        stringStore()
        val stream = "First"
        session.events.append(stream, joined)
        session.events.appendExpectingVersion(stream, 2, departed)
        session.saveChanges()

        assertEquals(2L, streamVersion(stream))
    }

    @Test
    fun should_not_append_events_when_unexpected_max_version_with_string_identifier() {
        val store = stringStore()
        val stream = "Another"
        session.events.append(stream, joined)
        session.saveChanges()

        session.events.appendExpectingVersion(stream, 2, departed)

        store.lightweightSession().use { other ->
            other.events.append(stream, MembersJoined(members = listOf("Egwene")), MembersDeparted(members = listOf("Perrin")))
            other.saveChanges()
        }

        assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        assertEquals(3L, streamVersion(stream))
    }

    @Test
    fun should_check_max_event_id_on_append_to_empty_stream() {
        val stream = UUID.randomUUID()
        // This should fail because it's expecting the version on the server to exist and be at 5 at the end of this
        session.events.appendExpectingVersion(stream, 5, joined)

        val refused = assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        assertTrue(refused.message!!.contains("expected 4 but was 0"), refused.message)
        assertNull(streamVersion(stream))
    }

    @Test
    fun happy_path_on_append_to_empty_stream() {
        val stream = UUID.randomUUID()
        // This should succeed because, yup, it puts you at exactly 1
        session.events.appendExpectingVersion(stream, 1, joined)
        session.saveChanges()

        assertEquals(1L, streamVersion(stream))
    }

    @Test
    fun should_assert_that_the_expected_version_would_be_impossible() {
        val stream = UUID.randomUUID()

        val refused = assertThrows(IllegalArgumentException::class.java) {
            session.events.appendExpectingVersion(stream, 1, joined, MembersDeparted(members = listOf("Gorgon")))
        }
        assertEquals("The expected version cannot be less than the number of events being appended", refused.message)
    }

    // =========== Marten: DocumentDbTests/Bugs/Storage/Bug_673_multiple_version_assertions.cs

    @Test
    fun replaces_the_max_version_assertion() {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use {
            it.events.append(streamId, WhateverEvent(), WhateverEvent())
            it.saveChanges()
        }

        store.lightweightSession().use {
            var expectedVersion = streamVersion(streamId)!! + 1
            it.events.appendExpectingVersion(streamId, expectedVersion, WhateverEvent())
            expectedVersion += 1
            it.events.appendExpectingVersion(streamId, expectedVersion, WhateverEvent())
            it.saveChanges()
        }
        assertEquals(4L, streamVersion(streamId))
    }

    @Test
    fun replaces_the_max_version_assertion_for_string_identity() {
        val store = stringStore()
        val streamId = UUID.randomUUID().toString()
        store.lightweightSession().use {
            it.events.append(streamId, WhateverEvent(), WhateverEvent())
            it.saveChanges()
        }

        store.lightweightSession().use {
            var expectedVersion = streamVersion(streamId)!! + 1
            it.events.appendExpectingVersion(streamId, expectedVersion, WhateverEvent())
            expectedVersion += 1
            it.events.appendExpectingVersion(streamId, expectedVersion, WhateverEvent())
            it.saveChanges()
        }
        assertEquals(4L, streamVersion(streamId))
    }

    // =========== Marten: EventSourcingTests/Bugs/Appending/Bug_2143_append_exclusive_then_append_throws_when_saving_changes.cs

    @Test
    fun stream_can_be_saved_when_combining_append_exclusive_and_append() {
        val streamId = UUID.randomUUID()
        session.events.append(streamId, QuestStarted("One"))
        session.saveChanges()

        session.events.appendExclusive(streamId)
        session.events.append(streamId, QuestStarted("Two"), QuestStarted("Three"))
        session.saveChanges()

        assertEquals(3L, streamVersion(streamId))
    }

    // =========== Marten: EventSourcingTests/FetchForWriting/assert_stream_version.cs

    private fun expecting(id: Any, expected: Long, aggregateType: Class<*>): StreamAction =
        (if (id is UUID) StreamAction(id, StreamActionType.APPEND) else StreamAction(id as String, StreamActionType.APPEND))
            .expectedVersionOnServer(expected).aggregateType(aggregateType)

    @Test
    fun happy_path_version_matches_Guid_identifier() {
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        session.queueOperation(store.events.assertVersionOperation(expecting(streamId, 3, SimpleAggregate::class.java)))
        session.saveChanges()
    }

    @Test
    fun happy_path_version_matches_string_identifier() {
        val store = stringStore()
        val streamKey = UUID.randomUUID().toString()
        session.events.startStream(SimpleAggregateAsString::class.java, streamKey, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        session.queueOperation(store.events.assertVersionOperation(expecting(streamKey, 3, SimpleAggregateAsString::class.java)))
        session.saveChanges()
    }

    @Test
    fun sad_path_version_mismatch_Guid_identifier() {
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        // the WRONG expected version: actual is 3
        session.queueOperation(store.events.assertVersionOperation(expecting(streamId, 2, SimpleAggregate::class.java)))

        val refused = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        assertEquals(EventStreamUnexpectedMaxEventIdException::class.java, refused.javaClass)
        assertTrue(refused.message!!.contains(streamId.toString()), refused.message)
        assertTrue(refused.message!!.contains("expected 2"), refused.message)
        assertTrue(refused.message!!.contains("was 3"), refused.message)
    }

    @Test
    fun sad_path_version_mismatch_string_identifier() {
        val store = stringStore()
        val streamKey = UUID.randomUUID().toString()
        session.events.startStream(SimpleAggregateAsString::class.java, streamKey, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        session.queueOperation(store.events.assertVersionOperation(expecting(streamKey, 2, SimpleAggregateAsString::class.java)))

        val refused = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        assertEquals(EventStreamUnexpectedMaxEventIdException::class.java, refused.javaClass)
        assertTrue(refused.message!!.contains(streamKey), refused.message)
        assertTrue(refused.message!!.contains("expected 2"), refused.message)
        assertTrue(refused.message!!.contains("was 3"), refused.message)
    }

    @Test
    fun sad_path_stream_does_not_exist_Guid_identifier() {
        val streamId = UUID.randomUUID()

        session.queueOperation(store.events.assertVersionOperation(expecting(streamId, 1, SimpleAggregate::class.java)))

        val refused = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        assertEquals(EventStreamUnexpectedMaxEventIdException::class.java, refused.javaClass)
    }

    @Test
    fun sad_path_stream_does_not_exist_string_identifier() {
        val store = stringStore()
        val streamKey = UUID.randomUUID().toString()

        session.queueOperation(store.events.assertVersionOperation(expecting(streamKey, 1, SimpleAggregateAsString::class.java)))

        val refused = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        assertEquals(EventStreamUnexpectedMaxEventIdException::class.java, refused.javaClass)
    }
}

/**
 * The guard on what an event can be (#43), in the schema `events_append_value_guard`: a number, a string, a
 * `UUID`, a boolean or a character where an event is expected is refused at the call, and nothing is queued.
 * The JVM's own. The slip it catches compiles in Kotlin: `append(streamId, version, event)` with an `Int` version
 * is the varargs `append`, with the number among the events.
 */
class EventDataGuardStoreTests : OneOffConfigurationsContext("events_append_value_guard") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun assertNothingQueued() {
        assertTrue(session.pendingChanges.streams().isEmpty())
        assertFalse(session.pendingChanges.hasOutstandingWork())
    }

    @Test
    fun an_int_version_among_the_events_of_an_append_is_refused_at_the_call() {
        val streamId = UUID.randomUUID()
        val version: Int = 3

        // this is the call that compiles and would have appended the number
        val refused = assertThrows(IllegalArgumentException::class.java) { session.events.append(streamId, version, AEvent()) }

        assertTrue(refused.message!!.startsWith("A java.lang.Integer cannot be appended as an event."), refused.message)
        assertTrue(refused.message!!.contains("appendExpectingVersion(stream, expectedVersion, events)"), refused.message)
        assertNothingQueued()
    }

    @Test
    fun a_number_a_string_a_uuid_a_boolean_or_a_character_is_refused_by_every_call_that_takes_events() {
        val values = listOf<Any>(3, 3L, 3.5, "a-key", UUID.randomUUID(), true, 'x')
        for (value in values) {
            assertThrows(IllegalArgumentException::class.java) { session.events.startStream(UUID.randomUUID(), AEvent(), value) }
            assertThrows(IllegalArgumentException::class.java) { session.events.startStream(SimpleAggregate::class.java, UUID.randomUUID(), listOf(value)) }
            assertThrows(IllegalArgumentException::class.java) { session.events.startNewStream(SimpleAggregate::class.java, value) }
            assertThrows(IllegalArgumentException::class.java) { session.events.append(UUID.randomUUID(), value) }
            assertThrows(IllegalArgumentException::class.java) { session.events.append(UUID.randomUUID(), listOf(AEvent(), value)) }
            assertThrows(IllegalArgumentException::class.java) { session.events.appendExpectingVersion(UUID.randomUUID(), 1, value) }
            assertNothingQueued()
        }
        session.saveChanges()
        store.storage.ensureEventStorageExists()
        assertEquals(0L, rows.count("mt_streams"))
    }

    // the shape the overload repro found: append(id, event, listOf(event2)) compiles and would store the list
    @Test
    fun a_collection_among_the_events_of_a_call_is_refused_at_the_call() {
        val streamId = UUID.randomUUID()

        val refused = assertThrows(IllegalArgumentException::class.java) { session.events.append(streamId, AEvent(), listOf(BEvent())) }

        assertTrue(refused.message!!.contains("cannot be appended as an event."), refused.message)
        assertTrue(refused.message!!.contains("An event cannot be a collection: pass the events one by one, or use the call that takes a collection of events"), refused.message)
        assertNothingQueued()

        val collections = listOf<Any>(listOf(BEvent()), setOf(BEvent()), mapOf("b" to BEvent()), arrayOf(BEvent()), emptyList<Any>(), ByteArray(2))
        for (collection in collections) {
            assertThrows(IllegalArgumentException::class.java) { session.events.startStream(UUID.randomUUID(), AEvent(), collection) }
            assertThrows(IllegalArgumentException::class.java) { session.events.startStream(SimpleAggregate::class.java, UUID.randomUUID(), collection) }
            assertThrows(IllegalArgumentException::class.java) { session.events.startNewStream(SimpleAggregate::class.java, AEvent(), collection) }
            assertThrows(IllegalArgumentException::class.java) { session.events.append(UUID.randomUUID(), collection) }
            // a collection of events whose element is a collection
            assertThrows(IllegalArgumentException::class.java) { session.events.append(UUID.randomUUID(), listOf(AEvent(), collection)) }
            assertThrows(IllegalArgumentException::class.java) { session.events.appendExpectingVersion(UUID.randomUUID(), 2, AEvent(), collection) }
            assertThrows(IllegalArgumentException::class.java) { session.events.append(UUID.randomUUID(), net.jasperfx.events.Event.of(collection)) }
            assertNothingQueued()
        }
        // an array that is not spread is one argument, and so one event
        assertThrows(IllegalArgumentException::class.java) { session.events.append(UUID.randomUUID(), arrayOf(AEvent(), BEvent())) }
        assertNothingQueued()
    }

    /** The calls that take a collection are unchanged: the guard sees each of its events, never the collection. */
    @Test
    fun a_collection_of_events_and_a_spread_array_are_stored_event_by_event() {
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, listOf(AEvent(), BEvent()))
        session.events.append(streamId, setOf(CEvent()))
        session.events.append(streamId, *arrayOf<Any>(AEvent(), BEvent()))
        session.events.appendExpectingVersion(streamId, 7, java.util.ArrayDeque<Any>(listOf(CEvent(), AEvent())))
        session.saveChanges()

        assertEquals(listOf("a_event", "b_event", "c_event", "a_event", "b_event", "c_event", "a_event"),
            store.querySession().use { it.events.fetchStream(streamId) }.map { it.eventTypeName() })
    }

    @Test
    fun the_same_through_the_handle_of_a_fetch_for_writing() {
        val stream = session.events.fetchForWriting(SimpleAggregate::class.java, UUID.randomUUID())
        assertThrows(IllegalArgumentException::class.java) { stream.appendMany(AEvent(), listOf(BEvent())) }
        assertThrows(IllegalArgumentException::class.java) { stream.appendOne(listOf(BEvent())) }

        assertThrows(IllegalArgumentException::class.java) { stream.appendOne(5) }
        assertThrows(IllegalArgumentException::class.java) { stream.appendMany(AEvent(), "a-key") }
        assertThrows(IllegalArgumentException::class.java) { stream.appendMany(listOf(UUID.randomUUID())) }
    }

    @Test
    fun an_event_the_application_wrapped_itself_is_checked_by_its_data() {
        assertThrows(IllegalArgumentException::class.java) { session.events.append(UUID.randomUUID(), net.jasperfx.events.Event.of(5)) }
        assertNothingQueued()
    }

    @Test
    fun a_refused_value_registers_no_event_type() {
        assertThrows(IllegalArgumentException::class.java) { session.events.append(UUID.randomUUID(), 5) }

        session.events.append(UUID.randomUUID(), AEvent())
        session.saveChanges()
        assertEquals(listOf(listOf<Any?>("a_event")), rows.select("distinct type", "mt_events"))
    }
}

/**
 * Which stream a refused save names when the save also starts another stream (#43), in the schema
 * `events_append_attribution`: Marten 10.7.0's `Bug_5914_batch_exception_attribution`, by name, under the default
 * append mode and under `Quick` (its theories also run `Rich`, which the JVM has not).
 *
 * `every_connection_lifetime_attributes_the_conflict_to_the_fetched_stream` has no twin: its rows are a pinned
 * connection, a transaction of the caller's and an ambient transaction, and a JVM session at read committed has
 * the one lifetime the four tests here run on.
 */
abstract class BatchExceptionAttributionTestsBase(schema: String, mode: EventAppendMode, exclusiveLock: Boolean = false) : AppendModeContext(schema, mode, exclusiveLock) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun startExistingStream(): UUID {
        val existing = UUID.randomUUID()
        store.lightweightSession().use {
            it.events.startStream(SimpleAggregate::class.java, existing, AEvent())
            it.saveChanges()
        }
        return existing
    }

    private fun commitBehindTheFetch(existing: UUID) = store.lightweightSession().use { other ->
        other.events.append(existing, BEvent())
        other.saveChanges()
    }

    private fun streamExists(id: UUID): Boolean = rows.streamRow(id) != null

    private fun shouldBeTheFetchedStreamsConflict(thrown: Throwable, existing: UUID) {
        assertEquals(EventStreamUnexpectedMaxEventIdException::class.java, thrown.javaClass)
        val ex = thrown as EventStreamUnexpectedMaxEventIdException
        assertEquals(existing, ex.id())
        assertEquals(SimpleAggregate::class.java, ex.aggregateType())
        assertTrue(ex.message!!.contains("expected 1 but was 2"), ex.message)
    }

    // =========== Marten: EventSourcingTests/Bugs/Bug_5914_batch_exception_attribution.cs

    @Test
    fun a_conflict_behind_a_new_stream_is_the_fetched_streams_concurrency_exception() {
        val existing = startExistingStream()
        val newId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, newId, AEvent())
        val stream = session.events.fetchForWriting<SimpleAggregate>(existing)
        stream.appendOne(CEvent())

        commitBehindTheFetch(existing)

        val thrown = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        shouldBeTheFetchedStreamsConflict(thrown, existing)
        assertFalse(streamExists(newId))
    }

    @Test
    fun a_conflict_ahead_of_a_new_stream_is_the_fetched_streams_concurrency_exception() {
        val existing = startExistingStream()

        val stream = session.events.fetchForWriting<SimpleAggregate>(existing)
        stream.appendOne(CEvent())
        val newId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, newId, AEvent())

        commitBehindTheFetch(existing)

        val thrown = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        shouldBeTheFetchedStreamsConflict(thrown, existing)
        assertFalse(streamExists(newId))
    }

    @Test
    fun a_duplicate_start_behind_a_new_stream_is_a_collision_on_the_duplicate() {
        val existing = startExistingStream()
        val newId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, newId, AEvent())
        session.events.startStream(SimpleAggregate::class.java, existing, AEvent())

        val ex = assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        assertEquals(existing, ex.id())
        assertFalse(streamExists(newId))
    }

    @Test
    fun a_duplicate_start_ahead_of_a_new_stream_is_a_collision_on_the_duplicate() {
        val existing = startExistingStream()
        val newId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, existing, AEvent())
        session.events.startStream(SimpleAggregate::class.java, newId, AEvent())

        val ex = assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        assertEquals(existing, ex.id())
        assertFalse(streamExists(newId))
    }

    // =========== the JVM's own: the same for the appends that name a version

    @Test
    fun a_conflict_of_an_optimistic_append_behind_a_new_stream_names_the_appended_stream() {
        val existing = startExistingStream()
        val newId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, newId, AEvent())
        session.events.appendOptimistic(existing, CEvent())

        commitBehindTheFetch(existing)

        val thrown = assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        assertEquals(existing, thrown.id())
        assertTrue(thrown.message!!.contains("expected 1 but was 2"), thrown.message)
        assertFalse(streamExists(newId))
    }

    @Test
    fun a_conflict_of_an_append_expecting_a_version_ahead_of_a_new_stream_names_the_appended_stream() {
        val existing = startExistingStream()
        val newId = UUID.randomUUID()

        session.events.appendExpectingVersion(existing, 2, CEvent())
        session.events.startStream(SimpleAggregate::class.java, newId, AEvent())

        commitBehindTheFetch(existing)

        val thrown = assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        assertEquals(existing, thrown.id())
        assertFalse(streamExists(newId))
    }
}

class BatchExceptionAttributionTests : BatchExceptionAttributionTestsBase("events_append_attribution", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The `Quick` rows of Marten's theories. */
class QuickBatchExceptionAttributionTests : BatchExceptionAttributionTestsBase("events_append_attribution_quick", EventAppendMode.QUICK)

/** Marten's `concurrent_start_stream_collision.RaceStarted`. */
class RaceStarted(var by: String = "")

/**
 * Hands out the connections of [source] with a `commit()` that waits for [release]: a save through it has sent
 * its statements and holds its transaction open, as a session on a transaction of the caller's does in Marten.
 */
class HeldCommits(private val source: DataSource) : DataSource by source {
    /** Counted down when a commit is reached. */
    val reached = CountDownLatch(1)
    val release = CountDownLatch(1)

    override fun getConnection(): Connection {
        val physical = source.connection
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            if (method.name == "commit") {
                reached.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
            try {
                method.invoke(physical, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Connection
    }
}

/**
 * Two sessions starting one stream at once (#43), in the schema `events_append_start_race`: Marten 10.7.0's
 * `concurrent_start_stream_collision`, under the default append mode and under `Quick`. Marten holds the first start open in a
 * transaction of the test's; a JVM session takes no transaction from its caller, so the first store's commit is
 * held instead ([HeldCommits]): the statements are sent and the transaction is open, which is the same state.
 */
abstract class ConcurrentStartStreamCollisionTestsBase(schema: String, mode: EventAppendMode, exclusiveLock: Boolean = false) : AppendModeContext(schema, mode, exclusiveLock) {
    // =========== Marten: EventSourcingTests/Bugs/Appending/concurrent_start_stream_collision.cs

    @Test
    fun losing_a_start_stream_race_throws_existing_stream_id_collision() {
        store.storage.applyAllConfiguredChangesToDatabase()
        val held = HeldCommits(dataSource())
        val firstStore = resources.add(inThisMode(StoreOptions.builder(held).databaseSchemaName(schemaName)).buildStore())
        val streamId = UUID.randomUUID()

        val first = CompletableFuture.runAsync {
            firstStore.lightweightSession().use {
                it.events.startStream(streamId, RaceStarted("first"))
                it.saveChanges()
            }
        }
        assertTrue(held.reached.await(10, TimeUnit.SECONDS), "the first start sent its statements and reached its commit")

        val second = CompletableFuture.runAsync {
            store.lightweightSession().use {
                it.events.startStream(streamId, RaceStarted("second"))
                it.saveChanges()
            }
        }
        Thread.sleep(1000)
        assertFalse(second.isDone, "the second start waits for the first one's transaction")

        held.release.countDown()
        first.get(10, TimeUnit.SECONDS)

        val lost = assertThrows(ExecutionException::class.java) { second.get(10, TimeUnit.SECONDS) }
        assertEquals(ExistingStreamIdCollisionException::class.java, lost.cause!!.javaClass)
        assertEquals(streamId, (lost.cause as ExistingStreamIdCollisionException).id())
    }
}

class ConcurrentStartStreamCollisionTests : ConcurrentStartStreamCollisionTestsBase("events_append_start_race", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The `Quick` row of Marten's theory: the loser's start is refused by the streams' key, not by the function. */
class QuickConcurrentStartStreamCollisionTests : ConcurrentStartStreamCollisionTestsBase("events_append_start_race_quick", EventAppendMode.QUICK)

/** Marten's `Bug_6066…Written` and `Bug_6083…LockOrderMoved`: an event that says which writer wrote it. */
class Written(var writer: Int = 0)

/** Marten's `WriteTally`: the versions of the events it saw, in the order it saw them. */
class WriteTally(var id: UUID? = null, var seen: List<Long> = emptyList())

class WriteTallyProjection : SingleStreamProjection<WriteTally, UUID, Any>() {
    override fun evolve(snapshot: WriteTally?, id: UUID, event: EventEnvelope<out Any>): WriteTally? =
        WriteTally(id, (snapshot?.seen ?: emptyList()) + event.version())
}

/** The same for a store whose streams are named by a string. */
class KeyedWriteTally(var id: String = "", var seen: List<Long> = emptyList())

class KeyedWriteTallyProjection : SingleStreamProjection<KeyedWriteTally, String, Any>() {
    override fun evolve(snapshot: KeyedWriteTally?, id: String, event: EventEnvelope<out Any>): KeyedWriteTally? =
        KeyedWriteTally(id, (snapshot?.seen ?: emptyList()) + event.version())
}

/**
 * Many writers on the same streams at once (#43), in the schema `events_append_concurrency`: Marten 10.7.0's
 * `event_append_concurrency_regressions`, by name, for the rows the JVM has: the default append mode and `Quick`,
 * each with and without the exclusive lock, both stream identities, and for `Bug_6083` two streams of one tenant and
 * one stream id of two tenants (#49). The JVM has no `Rich` mode.
 */
abstract class EventAppendConcurrencyRegressionsTestsBase(schema: String, mode: EventAppendMode, exclusiveLock: Boolean = false) : AppendModeContext(schema, mode, exclusiveLock) {
    private fun tallyStore(identity: StreamIdentity, tenancy: TenancyStyle = TenancyStyle.SINGLE): DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(identity).tenancyStyle(tenancy) }
        if (tenancy == TenancyStyle.CONJOINED) options.allDocumentsAreMultiTenanted()
        options.projections {
            if (identity == StreamIdentity.AS_GUID) it.add(WriteTallyProjection(), ProjectionLifecycle.LIVE)
            else it.add(KeyedWriteTallyProjection(), ProjectionLifecycle.LIVE)
        }
    }

    private fun isConflict(e: Throwable): Boolean = e is ConcurrencyException

    /** Runs [writers] writers at once, each on a thread of its own, and waits for them. */
    private fun runWriters(writers: Int, write: (Int) -> Unit) {
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val running = (0 until writers).map { w -> CompletableFuture.runAsync({ write(w) }, executor) }
            CompletableFuture.allOf(*running.toTypedArray()).get(120, TimeUnit.SECONDS)
        }
    }

    // =========== Marten: EventSourcingTests/Bugs/AppendConcurrency/Bug_6066_appends_and_exclusive_fetches_queue_on_the_stream_row.cs

    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun functionDefinition(): String = rows.functionDefinition("mt_quick_append_events")

    @Test
    fun an_existing_database_gets_the_function_that_locks_the_stream_row_first() {
        val store = storeOptions { options -> options.events { it.addEventType(Written::class.java) } }
        store.storage.applyAllConfiguredChangesToDatabase()

        // put the function back as it was before marten#6066, with no lock on the version read: the text is the
        // database's own definition of the function, less the lock
        // the lock is the store's: `for update` under the exclusive lock (Marten's theory rows)
        val lock = if (exclusiveLock) " for update" else " for no key update"
        val current = functionDefinition()
        assertTrue(current.contains(lock), current)
        val before6066 = current.replace(lock, "")
        rows.runDefinition(before6066)
        assertFalse(functionDefinition().contains(lock))

        assertThrows(Exception::class.java) { store.storage.assertDatabaseMatchesConfiguration() }

        store.storage.applyAllConfiguredChangesToDatabase()

        assertTrue(functionDefinition().contains(lock))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    private enum class Write { APPEND, FETCH_FOR_WRITING, FETCH_FOR_EXCLUSIVE_WRITING, APPEND_OPTIMISTIC }

    @Test
    fun writers_on_one_stream_never_deadlock() {
        val writers = 6
        val appendsPerWriter = 12
        val store = tallyStore(StreamIdentity.AS_GUID)
        val id = UUID.randomUUID()
        store.lightweightSession().use {
            it.events.startStream(WriteTally::class.java, id, Written(-1))
            it.saveChanges()
        }

        val failures = ConcurrentLinkedQueue<String>()
        runWriters(writers) { writer ->
            var done = 0
            var attempt = 0
            while (done < appendsPerWriter && attempt < appendsPerWriter * 50) {
                val kind = Write.entries[(writer + attempt) % Write.entries.size]
                attempt++
                try {
                    store.lightweightSession().use { session ->
                        when (kind) {
                            Write.APPEND -> session.events.append(id, Written(writer))
                            Write.FETCH_FOR_WRITING -> session.events.fetchForWriting(WriteTally::class.java, id).appendOne(Written(writer))
                            Write.FETCH_FOR_EXCLUSIVE_WRITING -> session.events.fetchForExclusiveWriting(WriteTally::class.java, id).appendOne(Written(writer))
                            Write.APPEND_OPTIMISTIC -> session.events.appendOptimistic(id, Written(writer))
                        }
                        session.saveChanges()
                    }
                    done++
                } catch (e: Throwable) {
                    if (!isConflict(e)) {
                        failures.add("$kind by writer $writer: $e")
                        return@runWriters
                    }
                }
            }
            if (done < appendsPerWriter) failures.add("Writer $writer only appended $done times")
        }

        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
        val expected = (1L..1L + writers * appendsPerWriter).toList()
        store.lightweightSession().use { query ->
            assertEquals(expected, query.events.fetchStream(id).map { it.version() })
            assertEquals(expected, query.events.fetchForWriting(WriteTally::class.java, id).aggregate()!!.seen)
        }
    }

    // =========== Marten: EventSourcingTests/Bugs/AppendConcurrency/Bug_6083_multi_stream_appends_lock_streams_in_a_stable_order.cs

    /** Marten's `Tenancy`: two streams, two streams of one tenant, or one stream id of two tenants. */
    enum class AppendedBy { SINGLE, CONJOINED, CONJOINED_ACROSS_TENANTS }

    private fun oppositeOrders(identity: StreamIdentity, expectedVersions: Boolean, by: AppendedBy = AppendedBy.SINGLE) {
        val writersPerDirection = 3
        val savesPerWriter = 25
        val store = tallyStore(identity, if (by == AppendedBy.SINGLE) TenancyStyle.SINGLE else TenancyStyle.CONJOINED)
        fun newId(): Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else "stream-" + UUID.randomUUID()
        val first = newId()
        val targets: List<Pair<String, Any>> = when (by) {
            AppendedBy.SINGLE -> listOf(StorageConstants.DEFAULT_TENANT_ID to first, StorageConstants.DEFAULT_TENANT_ID to newId())
            AppendedBy.CONJOINED -> listOf("red" to first, "red" to newId())
            AppendedBy.CONJOINED_ACROSS_TENANTS -> listOf("red" to first, "blue" to first)
        }
        for ((tenant, target) in targets) {
            store.lightweightSession(tenant).use {
                if (target is UUID) it.events.startStream(WriteTally::class.java, target, Written(-1))
                else it.events.startStream(KeyedWriteTally::class.java, target as String, Written(-1))
                it.saveChanges()
            }
        }

        fun append(session: DocumentSession, target: Any, moved: Written) {
            when {
                target is UUID && expectedVersions -> session.events.fetchForWriting(WriteTally::class.java, target).appendOne(moved)
                target is UUID -> session.events.append(target, moved)
                expectedVersions -> session.events.fetchForWriting(KeyedWriteTally::class.java, target as String).appendOne(moved)
                else -> session.events.append(target as String, moved)
            }
        }

        val failures = ConcurrentLinkedQueue<String>()
        val saved = AtomicInteger()
        val reversed = targets.reversed()
        runWriters(writersPerDirection * 2) { writer ->
            val order = if (writer % 2 == 0) targets else reversed
            var done = 0
            var attempt = 0
            while (done < savesPerWriter && attempt < savesPerWriter * 50) {
                attempt++
                try {
                    store.lightweightSession(order[0].first).use { session ->
                        for ((tenant, target) in order) append(session.forTenant(tenant), target, Written(writer))
                        session.saveChanges()
                    }
                    done++
                    saved.incrementAndGet()
                } catch (e: Throwable) {
                    if (!isConflict(e)) {
                        failures.add("Writer $writer: $e")
                        return@runWriters
                    }
                }
            }
            if (done < savesPerWriter) failures.add("Writer $writer only saved $done times")
        }

        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
        assertEquals(writersPerDirection * 2 * savesPerWriter, saved.get())
        val expected = (1L..1L + saved.get()).toList()
        for ((tenant, target) in targets) {
            store.querySession(tenant).use { query ->
                val events = if (target is UUID) query.events.fetchStream(target) else query.events.fetchStream(target as String)
                assertEquals(expected, events.map { it.version() })
            }
        }
    }

    @Test
    fun sessions_appending_to_the_same_streams_in_opposite_orders_never_deadlock() = oppositeOrders(StreamIdentity.AS_GUID, false)

    @Test
    fun sessions_appending_to_the_same_streams_in_opposite_orders_never_deadlock_with_expected_versions() =
        oppositeOrders(StreamIdentity.AS_GUID, true)

    @Test
    fun sessions_appending_to_the_same_streams_in_opposite_orders_never_deadlock_with_string_identity() =
        oppositeOrders(StreamIdentity.AS_STRING, false)

    @Test
    fun sessions_appending_to_the_same_streams_in_opposite_orders_never_deadlock_with_string_identity_and_expected_versions() =
        oppositeOrders(StreamIdentity.AS_STRING, true)

    @ParameterizedTest
    @CsvSource(
        "CONJOINED,AS_GUID,false", "CONJOINED,AS_GUID,true", "CONJOINED_ACROSS_TENANTS,AS_GUID,false", "CONJOINED_ACROSS_TENANTS,AS_GUID,true",
        "CONJOINED_ACROSS_TENANTS,AS_STRING,false", "CONJOINED_ACROSS_TENANTS,AS_STRING,true",
    )
    fun sessions_appending_to_the_same_streams_in_opposite_orders_never_deadlock_under_conjoined_tenancy(by: AppendedBy, identity: StreamIdentity, expectedVersions: Boolean) =
        oppositeOrders(identity, expectedVersions, by)
}

class EventAppendConcurrencyRegressionsTests : EventAppendConcurrencyRegressionsTestsBase("events_append_concurrency", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The `Quick` rows of Marten's theories. */
class QuickEventAppendConcurrencyRegressionsTests : EventAppendConcurrencyRegressionsTestsBase("events_append_concurrency_quick", EventAppendMode.QUICK)

/** Marten's `(Quick, true)` row: the `Quick` mode with `useExclusiveLockOnConcurrentAppends`. */
class QuickExclusiveLockEventAppendConcurrencyRegressionsTests :
    EventAppendConcurrencyRegressionsTestsBase("events_append_concurrency_quick_lock", EventAppendMode.QUICK, exclusiveLock = true)

/** The default mode with `useExclusiveLockOnConcurrentAppends`. */
class ExclusiveLockEventAppendConcurrencyRegressionsTests :
    EventAppendConcurrencyRegressionsTestsBase("events_append_concurrency_lock", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, exclusiveLock = true)

/**
 * A save that loses on its expected version draws no sequence (#43), in the schema `events_append_occ_gap`:
 * Marten 10.7.0's `Bug_4765_quick_occ_no_sequence_gap`, by name, under the default append mode, under `Quick` and
 * under `Quick` with the exclusive lock; the test with the daemon is the daemon's.
 */
abstract class QuickOccNoSequenceGapTestsBase(schema: String, mode: EventAppendMode, exclusiveLock: Boolean = false) : AppendModeContext(schema, mode, exclusiveLock) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    // =========== Marten: EventSourcingTests/Bugs/Bug_4765_quick_occ_no_sequence_gap.cs

    @Test
    fun occ_loser_leaves_no_sequence_gap() {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { seed ->
            seed.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent())
            seed.saveChanges()
        }

        store.lightweightSession().use { s1 ->
            store.lightweightSession().use { s2 ->
                val w1 = s1.events.fetchForWriting(SimpleAggregate::class.java, streamId)
                val w2 = s2.events.fetchForWriting(SimpleAggregate::class.java, streamId)
                w1.appendOne(CEvent())
                w2.appendMany(DEvent(), EEvent())

                s1.saveChanges()
                assertThrows(ConcurrencyException::class.java) { s2.saveChanges() }
            }
        }

        // the loser was refused before the function drew a sequence: the sequence stands at the last stored event
        val lastValue = rows.select("last_value", "mt_events_sequence")[0][0] as Long
        val maxSeq = rows.select("max(seq_id)", "mt_events")[0][0] as Long
        assertEquals(maxSeq, lastValue)
        assertEquals(3L, rows.count("mt_events"))
        assertEquals(0L, rows.select("count(*)", "mt_events", "where type = 'tombstone'")[0][0])
    }

    @Test
    fun quick_append_function_is_idempotent_with_expected_version() {
        store.storage.ensureEventStorageExists()
        store.storage.applyAllConfiguredChangesToDatabase()

        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test
    fun quick_mode_uses_server_timestamp_on_optimistic_path() {
        assumeTrue(quick, "The Quick row: the function stamps an append with the server's now()")
        // the client's clock is far in the past: under Quick an append must not carry it
        val staleClientTime = Instant.parse("2000-06-15T12:00:00Z")
        val store = storeOptions { options -> options.events { it.clock(Clock.fixed(staleClientTime, ZoneOffset.UTC)) } }

        val streamId = UUID.randomUUID()
        store.lightweightSession().use { seed ->
            seed.events.startStream(SimpleAggregate::class.java, streamId, AEvent())
            seed.saveChanges()
        }
        val before = Instant.now().minusSeconds(60)
        store.lightweightSession().use { session ->
            val stream = session.events.fetchForWriting(SimpleAggregate::class.java, streamId)
            stream.appendOne(BEvent())
            session.saveChanges()
        }

        val persisted = store.querySession().use { it.events.fetchStream(streamId) }.last()
        assertEquals(2L, persisted.version())
        assertTrue(persisted.timestamp().isAfter(before), "the server's time, not the client's stale clock: " + persisted.timestamp())
        // the start is the one write under Quick that keeps the client's clock, as in Marten
        assertEquals(2000L, rows.select("extract(year from timestamp at time zone 'UTC')::bigint", "mt_events", "where stream_id = ? and version = 1", streamId)[0][0])
    }

    @Test
    fun quick_with_server_timestamps_uses_client_timestamp_on_optimistic_path() {
        assumeTrue(!quick, "The QuickWithServerTimestamps row")
        // the default mode takes its timestamps from the store's clock: the function binds the array the client sent
        val clientTime = Instant.parse("2000-06-15T12:00:00Z")
        val store = storeOptions { options -> options.events { it.clock(Clock.fixed(clientTime, ZoneOffset.UTC)) } }

        val streamId = UUID.randomUUID()
        store.lightweightSession().use { seed ->
            seed.events.startStream(SimpleAggregate::class.java, streamId, AEvent())
            seed.saveChanges()
        }
        store.lightweightSession().use { session ->
            val stream = session.events.fetchForWriting(SimpleAggregate::class.java, streamId)
            stream.appendOne(BEvent())
            session.saveChanges()
        }

        val persisted = store.querySession().use { it.events.fetchStream(streamId) }.last()
        assertEquals(2L, persisted.version())
        assertEquals(clientTime, persisted.timestamp())
        assertEquals(2000L, rows.select("extract(year from timestamp at time zone 'UTC')::bigint", "mt_events", "where stream_id = ? and version = 2", streamId)[0][0])
    }
}

class QuickOccNoSequenceGapTests : QuickOccNoSequenceGapTestsBase("events_append_occ_gap", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The `Quick` rows of Marten's theories. */
class QuickModeQuickOccNoSequenceGapTests : QuickOccNoSequenceGapTestsBase("events_append_occ_gap_quick", EventAppendMode.QUICK)

/** Marten's `exclusiveLock` configuration of the same store, under both modes' function. */
class ExclusiveLockQuickOccNoSequenceGapTests : QuickOccNoSequenceGapTestsBase("events_append_occ_gap_lock", EventAppendMode.QUICK, exclusiveLock = true)
