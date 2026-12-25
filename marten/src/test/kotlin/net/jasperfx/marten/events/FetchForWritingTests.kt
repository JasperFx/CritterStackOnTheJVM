package net.jasperfx.marten.events

import net.jasperfx.ConcurrencyException
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.StreamLockedException
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.SnapshotLifecycle
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.postgresql.core.BaseConnection
import org.postgresql.core.TransactionState
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** Marten's `SimpleAggregateAsString`: [SimpleAggregate] for a store whose streams are named by a string. */
@Aggregate
class SimpleAggregateAsString {
    var version: Int = 0
    var id: String = ""
    var aCount: Int = 0
    var bCount: Int = 0
    var cCount: Int = 0
    var dCount: Int = 0
    var eCount: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) { aCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: BEvent) { bCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: CEvent) { cCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: DEvent) { dCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: EEvent) { eCount++ }
}

/** Marten's `SimpleAggregate2`: its `long` version is mapped as the document's revision by the mapping, not found by name. */
@Aggregate
class SimpleAggregate2 {
    var version: Long = 0
    var id: UUID = UUID(0L, 0L)
    var aCount: Int = 0
    var bCount: Int = 0
    var cCount: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) { aCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: BEvent) { bCount++ }
    @Suppress("UNUSED_PARAMETER") fun apply(e: CEvent) { cCount++ }
}

/** Marten's `EventA`, `SomeProjection` and `SomeOtherProjection`: two aggregates over one kind of stream. */
class EventA

@Aggregate
class SomeProjection {
    var id: UUID = UUID(0L, 0L)
    var a: Int = 0
    var version: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: EventA) { a++ }
}

@Aggregate
class SomeOtherProjection {
    var id: UUID = UUID(0L, 0L)
    var a: Int = 0
    var version: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: EventA) { a++ }
}

/**
 * The tests Marten's live and inline fetch-for-writing suites share, by name: each suite runs them on its own
 * configuration, an aggregate built from the stream's events or one an inline projection keeps as a document.
 *
 * Marten's `_in_batch` twins wait for the batched fetch, and its fetch-latest, natural-key, write-cache and
 * multi-tenanted tests for their nodes.
 */
abstract class FetchingAggregatesForWritingTests(schema: String, private val inline: Boolean) : OneOffConfigurationsContext(schema) {
    /** The schema's rows, read apart from this file: see [TestRows]. */
    private val rows = TestRows({ dataSource() }, { schemaName })

    /** `mt_streams.version` of one stream, or null when it is not stored: Marten's tests read `FetchStreamStateAsync`. */
    protected fun streamVersion(id: Any): Long? = rows.streamVersion(id)

    /** The suite's store with streams named by a `UUID`: `SimpleAggregate` live, or as an inline snapshot. */
    protected fun guidStore(configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore = storeOptions { options ->
        if (inline) options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) }
        configure(options)
    }

    /** The same with streams named by a string, for `SimpleAggregateAsString`. */
    protected fun stringStore(): DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        if (inline) options.projections { it.snapshot(SimpleAggregateAsString::class.java, SnapshotLifecycle.INLINE) }
    }

    protected fun sixEvents(): List<Any> = listOf(AEvent(), BEvent(), BEvent(), BEvent(), CEvent(), CEvent())

    protected fun startGuidStream(): UUID {
        val streamId = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, sixEvents())
        session.saveChanges()
        return streamId
    }

    protected fun startStringStream(): String {
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(SimpleAggregateAsString::class.java, streamId, sixEvents())
        session.saveChanges()
        return streamId
    }

    private fun oneSecond(): SessionOptions = SessionOptions.builder().timeout(Duration.ofSeconds(1)).build()

    @Test
    fun fetch_new_stream_for_writing_Guid_identifier() {
        guidStore()
        val streamId = UUID.randomUUID()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        assertNull(stream.aggregate())
        assertEquals(0L, stream.currentVersion())

        stream.appendOne(AEvent())
        stream.appendMany(BEvent(), BEvent(), BEvent())
        stream.appendMany(CEvent(), CEvent())
        session.saveChanges()

        val document = session.events.aggregateStream<SimpleAggregate>(streamId)!!
        assertEquals(1, document.aCount)
        assertEquals(3, document.bCount)
        assertEquals(2, document.cCount)
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier() {
        guidStore()
        val streamId = startGuidStream()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())

        val document = stream.aggregate()!!
        assertEquals(streamId, document.id)
        assertEquals(1, document.aCount)
        assertEquals(3, document.bCount)
        assertEquals(2, document.cCount)
    }

    @Test
    fun fetch_new_stream_for_writing_string_identifier() {
        stringStore()
        val streamId = UUID.randomUUID().toString()

        val stream = session.events.fetchForWriting<SimpleAggregateAsString>(streamId)
        assertNull(stream.aggregate())
        assertEquals(0L, stream.currentVersion())

        stream.appendOne(AEvent())
        stream.appendMany(BEvent(), BEvent(), BEvent())
        stream.appendMany(CEvent(), CEvent())
        session.saveChanges()

        val document = session.events.aggregateStream<SimpleAggregateAsString>(streamId)!!
        assertEquals(1, document.aCount)
        assertEquals(3, document.bCount)
        assertEquals(2, document.cCount)
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier() {
        stringStore()
        val streamId = startStringStream()

        val stream = session.events.fetchForWriting<SimpleAggregateAsString>(streamId)
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())

        val document = stream.aggregate()!!
        assertEquals(streamId, document.id)
        assertEquals(1, document.aCount)
        assertEquals(3, document.bCount)
        assertEquals(2, document.cCount)
    }

    @Test
    fun fetch_existing_stream_exclusively_happy_path_for_writing_Guid_identifier() {
        guidStore()
        val streamId = startGuidStream()

        val stream = session.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())

        val document = stream.aggregate()!!
        assertEquals(streamId, document.id)
        assertEquals(1, document.aCount)
        assertEquals(3, document.bCount)
        assertEquals(2, document.cCount)
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_sad_path() {
        val store = guidStore()
        val streamId = startGuidStream()

        store.lightweightSession().use { otherSession ->
            otherSession.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)

            // The second fetch can only end by timing out on the row lock, so give it a one-second command timeout
            store.lightweightSession(oneSecond()).use { blocked ->
                val ex = assertThrows(StreamLockedException::class.java) {
                    // Try to load it again, but it's locked
                    blocked.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
                }
                assertEquals(streamId, ex.streamId())
            }
        }
    }

    @Test
    fun fetch_existing_stream_exclusively_happy_path_for_writing_string_identifier() {
        stringStore()
        val streamId = startStringStream()

        val stream = session.events.fetchForExclusiveWriting<SimpleAggregateAsString>(streamId)
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())

        val document = stream.aggregate()!!
        assertEquals(streamId, document.id)
        assertEquals(1, document.aCount)
        assertEquals(3, document.bCount)
        assertEquals(2, document.cCount)
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier_sad_path() {
        val store = stringStore()
        val streamId = startStringStream()

        store.lightweightSession().use { otherSession ->
            otherSession.events.fetchForExclusiveWriting<SimpleAggregateAsString>(streamId)

            store.lightweightSession(oneSecond()).use { blocked ->
                assertThrows(StreamLockedException::class.java) {
                    blocked.events.fetchForExclusiveWriting<SimpleAggregateAsString>(streamId)
                }
            }
        }
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version() {
        guidStore()
        val streamId = startGuidStream()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId, 6)
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())

        stream.appendOne(EEvent())
        session.saveChanges()
        assertEquals(7L, streamVersion(streamId))
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version_immediate_sad_path() {
        guidStore()
        val streamId = startGuidStream()

        val ex = assertThrows(ConcurrencyException::class.java) {
            session.events.fetchForWriting<SimpleAggregate>(streamId, 5)
        }
        assertEquals("Expected the existing version to be 5, but was 6", ex.message)
        assertEquals(SimpleAggregate::class.java, ex.documentType)
        assertEquals(streamId, ex.id)
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version_sad_path_on_save_changes() {
        val store = guidStore()
        val streamId = startGuidStream()

        // This should be fine
        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId, 6)
        stream.appendOne(EEvent())

        // Get in between and run other events in a different session
        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamId, EEvent())
            otherSession.saveChanges()
        }

        // The version is now off
        val ex = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        assertTrue(ex is EventStreamUnexpectedMaxEventIdException, "the save's refusal is the function's version check: $ex")
        assertEquals(7L, streamVersion(streamId))
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier_with_expected_version() {
        stringStore()
        val streamId = startStringStream()

        val stream = session.events.fetchForWriting<SimpleAggregateAsString>(streamId, 6)
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())

        stream.appendOne(EEvent())
        session.saveChanges()
        assertEquals(7L, streamVersion(streamId))
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier_with_expected_version_immediate_sad_path() {
        stringStore()
        val streamId = startStringStream()

        assertThrows(ConcurrencyException::class.java) {
            session.events.fetchForWriting<SimpleAggregateAsString>(streamId, 5)
        }
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier_with_expected_version_sad_path_on_save_changes() {
        val store = stringStore()
        val streamId = startStringStream()

        // This should be fine
        val stream = session.events.fetchForWriting<SimpleAggregateAsString>(streamId, 6)
        stream.appendOne(EEvent())

        // Get in between and run other events in a different session
        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamId, EEvent())
            otherSession.saveChanges()
        }

        // The version is now off
        assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
    }

    // =========== the JVM's own, on both plans

    @Test
    fun the_handle_carries_the_streams_identity_and_what_was_appended_to_it() {
        guidStore()
        val streamId = startGuidStream()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        assertEquals(streamId, stream.id())
        assertNull(stream.key())
        assertEquals(6L, stream.startingVersion())
        assertTrue(stream.events().isEmpty())

        stream.appendOne(DEvent())
        stream.appendMany(listOf(EEvent(), EEvent()))
        assertEquals(6L, stream.startingVersion())
        assertEquals(9L, stream.currentVersion())
        assertEquals(listOf(DEvent::class.java, EEvent::class.java, EEvent::class.java), stream.events().map { it.data()!!.javaClass })
        assertEquals(streamId, stream.events()[0].streamId())

        session.saveChanges()
        // the save numbered them
        assertEquals(listOf(7L, 8L, 9L), stream.events().map { it.version() })
        assertEquals(9L, streamVersion(streamId))
    }

    @Test
    fun a_handle_that_appends_nothing_writes_nothing() {
        guidStore()
        val streamId = startGuidStream()

        session.events.fetchForWriting<SimpleAggregate>(streamId)
        assertFalse(session.pendingChanges.hasOutstandingWork())
        assertEquals(0, WireCounter.roundTripsOf { session.saveChanges() })
        assertEquals(6L, streamVersion(streamId))
    }

    @Test
    fun a_fetch_of_a_new_stream_that_appends_nothing_starts_no_stream() {
        guidStore()
        val streamId = UUID.randomUUID()

        session.events.fetchForWriting<SimpleAggregate>(streamId)
        session.saveChanges()
        assertNull(streamVersion(streamId))
    }

    // =========== Marten: EventSourcingTests/FetchForWriting/always_enforce_consistency.cs (11 of 11; the two of
    // always_enforce_consistency_conjoined_tenancy.cs wait for conjoined event tenancy)

    @Test
    fun default_value_is_false_Guid_identifier() {
        guidStore()
        val streamId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        assertFalse(stream.alwaysEnforceConsistency())
    }

    @Test
    fun default_value_is_false_string_identifier() {
        stringStore()
        val streamKey = UUID.randomUUID().toString()

        session.events.startStream(SimpleAggregateAsString::class.java, streamKey, AEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregateAsString>(streamKey)
        assertFalse(stream.alwaysEnforceConsistency())
    }

    @Test
    fun save_changes_without_events_and_no_consistency_flag_does_not_throw_Guid_identifier() {
        guidStore()
        val streamId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent())
        session.saveChanges()

        session.events.fetchForWriting<SimpleAggregate>(streamId)

        // no event appended and no check asked for: nothing to save
        assertFalse(session.pendingChanges.hasOutstandingWork())
        session.saveChanges()
    }

    @Test
    fun enforce_consistency_happy_path_no_events_Guid_identifier() {
        guidStore()
        val streamId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        stream.alwaysEnforceConsistency(true)
        assertTrue(session.pendingChanges.hasOutstandingWork())

        // nothing appended: the save still passes, because the version has not moved
        session.saveChanges()
        assertEquals(3L, streamVersion(streamId))
    }

    @Test
    fun enforce_consistency_happy_path_no_events_string_identifier() {
        stringStore()
        val streamKey = UUID.randomUUID().toString()

        session.events.startStream(SimpleAggregateAsString::class.java, streamKey, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregateAsString>(streamKey)
        stream.alwaysEnforceConsistency(true)

        session.saveChanges()
        assertEquals(3L, streamVersion(streamKey))
    }

    @Test
    fun enforce_consistency_sad_path_no_events_Guid_identifier() {
        val store = guidStore()
        val streamId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        stream.alwaysEnforceConsistency(true)

        // events from another session
        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamId, DEvent())
            otherSession.saveChanges()
        }

        // the save fails: the version has moved
        val refused = assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
        assertEquals(streamId, (refused as EventStreamUnexpectedMaxEventIdException).id)
    }

    @Test
    fun enforce_consistency_sad_path_no_events_string_identifier() {
        val store = stringStore()
        val streamKey = UUID.randomUUID().toString()

        session.events.startStream(SimpleAggregateAsString::class.java, streamKey, AEvent(), BEvent(), CEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregateAsString>(streamKey)
        stream.alwaysEnforceConsistency(true)

        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamKey, DEvent())
            otherSession.saveChanges()
        }

        assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
    }

    @Test
    fun enforce_consistency_with_events_works_as_before_Guid_identifier() {
        guidStore()
        val streamId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        stream.alwaysEnforceConsistency(true)

        // with events the save is the append's own check
        stream.appendOne(CEvent())
        session.saveChanges()

        val aggregate = session.events.aggregateStream<SimpleAggregate>(streamId)
        assertEquals(1, aggregate!!.cCount)
    }

    @Test
    fun enforce_consistency_with_events_works_as_before_string_identifier() {
        stringStore()
        val streamKey = UUID.randomUUID().toString()

        session.events.startStream(SimpleAggregateAsString::class.java, streamKey, AEvent(), BEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregateAsString>(streamKey)
        stream.alwaysEnforceConsistency(true)

        stream.appendOne(CEvent())
        session.saveChanges()

        val aggregate = session.events.aggregateStream<SimpleAggregateAsString>(streamKey)
        assertEquals(1, aggregate!!.cCount)
    }

    @Test
    fun enforce_consistency_with_events_sad_path_Guid_identifier() {
        val store = guidStore()
        val streamId = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        stream.alwaysEnforceConsistency(true)
        stream.appendOne(CEvent())

        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamId, DEvent())
            otherSession.saveChanges()
        }

        assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
    }

    @Test
    fun enforce_consistency_with_events_sad_path_string_identifier() {
        val store = stringStore()
        val streamKey = UUID.randomUUID().toString()

        session.events.startStream(SimpleAggregateAsString::class.java, streamKey, AEvent(), BEvent())
        session.saveChanges()

        val stream = session.events.fetchForWriting<SimpleAggregateAsString>(streamKey)
        stream.alwaysEnforceConsistency(true)
        stream.appendOne(CEvent())

        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamKey, DEvent())
            otherSession.saveChanges()
        }

        assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
    }

    // =========== the JVM's own: the check a handle asks for

    @Test
    fun a_handle_that_asks_for_no_check_and_appends_nothing_is_not_checked_at_the_save() {
        val store = guidStore()
        val streamId = startGuidStream()

        session.events.fetchForWriting<SimpleAggregate>(streamId)

        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamId, EEvent())
            otherSession.saveChanges()
        }

        session.saveChanges()
    }

    @Test
    fun a_checked_handle_of_a_stream_that_was_never_stored_passes_at_version_zero() {
        guidStore()
        val streamId = UUID.randomUUID()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        stream.alwaysEnforceConsistency(true)

        // a stream that does not exist is at version 0, which is what the handle expects (marten#5345)
        session.saveChanges()
        assertNull(streamVersion(streamId))
    }

    // =========== the JVM's own: the lock of an exclusive fetch

    @Test
    fun an_exclusive_fetch_holds_the_streams_row_until_the_save() {
        val store = guidStore()
        val streamId = startGuidStream()

        val stream = session.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
        stream.appendOne(DEvent())

        // a plain append from another session waits for the row, and is written after the holder's save
        val waiting = CompletableFuture.supplyAsync {
            store.lightweightSession().use { other ->
                other.events.append(streamId, EEvent())
                other.saveChanges()
            }
            true
        }
        Thread.sleep(300)
        assertFalse(waiting.isDone, "the append has to wait for the lock the exclusive fetch took")

        session.saveChanges()
        assertTrue(waiting.get(10, TimeUnit.SECONDS))
        assertEquals(8L, streamVersion(streamId))
        val events = session.events.fetchStream(streamId)
        assertEquals(listOf(DEvent::class.java, EEvent::class.java), events.takeLast(2).map { it.data()!!.javaClass })
    }

    @Test
    fun closing_the_session_gives_up_the_lock_of_an_exclusive_fetch() {
        val store = guidStore()
        val streamId = startGuidStream()

        store.lightweightSession().use { holder ->
            holder.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
        }

        store.lightweightSession(oneSecond()).use { next ->
            assertEquals(6L, next.events.fetchForExclusiveWriting<SimpleAggregate>(streamId).startingVersion())
        }
    }

    /**
     * The lead's condition: a writer that waits out its command timeout gets `StreamLockedException`, and the
     * connection it waited on is clean when the session gives it back. The waiting writer's store hands out its
     * connections through [ReturnedConnections], which asks the driver for each one's transaction state at the
     * moment it is returned: a session that left its failed transaction to the pool would return one that is not
     * idle.
     */
    @Test
    fun a_writer_that_waits_out_its_command_timeout_is_refused_and_leaves_its_connection_clean() {
        guidStore()
        val streamId = startGuidStream()
        val returned = ReturnedConnections(dataSource())
        val waiting = resources.add(StoreOptions.builder(returned).databaseSchemaName(schemaName)
            .also { if (inline) it.projections { p -> p.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) } }
            .buildStore())

        store.lightweightSession().use { holder ->
            holder.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)

            waiting.lightweightSession(oneSecond()).use { blocked ->
                assertThrows(StreamLockedException::class.java) { blocked.events.fetchForExclusiveWriting<SimpleAggregate>(streamId) }
                // what the store returned while it started up is not the point: only this session's connection is
                returned.states.clear()
                assertEquals(1, returned.out(), "the refused session still has its connection, with its failed transaction")
            }
            assertEquals(listOf(TransactionState.IDLE), returned.states.toList(),
                "the refused session rolled its failed transaction back before it gave the connection back")
            assertEquals(0, returned.out())

            // and the writer's store reads on at once, while the row is still locked
            waiting.querySession().use { assertEquals(6, it.events.fetchStream(streamId).size) }
        }

        // once the holder has closed without saving, the writer that was refused takes the lock and writes
        waiting.lightweightSession(oneSecond()).use { next ->
            val stream = next.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
            assertEquals(6L, stream.startingVersion())
            stream.appendOne(DEvent())
            next.saveChanges()
        }
        assertEquals(7L, streamVersion(streamId))
        assertTrue(returned.states.all { it == TransactionState.IDLE }, "every connection came back idle: ${returned.states}")
    }

    @Test
    fun after_the_save_of_an_exclusive_fetch_the_session_holds_nothing_again() {
        val store = guidStore()
        val streamId = startGuidStream()

        val stream = session.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
        stream.appendOne(DEvent())
        session.saveChanges()

        // another session takes the lock while this one is still open, and this one still reads
        store.lightweightSession(oneSecond()).use { other ->
            other.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
            assertEquals(7, session.events.fetchStream(streamId).size)
        }
    }

    @Test
    fun a_fetch_refused_for_its_expected_version_leaves_the_session_usable_and_tracks_no_stream() {
        guidStore()
        val streamId = startGuidStream()

        assertThrows(ConcurrencyException::class.java) { session.events.fetchForWriting<SimpleAggregate>(streamId, 2) }
        assertTrue(session.pendingChanges.streams().isEmpty())

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId, 6)
        stream.appendOne(DEvent())
        session.saveChanges()
        assertEquals(7L, streamVersion(streamId))
    }

    @Test
    fun a_handle_can_be_moved_on_after_its_save_and_used_again() {
        guidStore()
        val streamId = startGuidStream()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        stream.appendOne(DEvent())
        // while the events wait for the save there is nothing to move on to
        stream.tryFastForwardVersion()
        assertEquals(6L, stream.startingVersion())
        session.saveChanges()

        stream.tryFastForwardVersion()
        assertEquals(7L, stream.startingVersion())
        assertEquals(7L, stream.currentVersion())
        stream.appendOne(EEvent())
        session.saveChanges()
        assertEquals(8L, streamVersion(streamId))
    }

    @Test
    fun two_sessions_fetching_a_new_stream_the_second_save_collides() {
        val store = guidStore()
        val streamId = UUID.randomUUID()

        val first = session.events.fetchForWriting<SimpleAggregate>(streamId)
        store.lightweightSession().use { other ->
            val second = other.events.fetchForWriting<SimpleAggregate>(streamId)
            first.appendOne(AEvent())
            session.saveChanges()

            second.appendOne(BEvent())
            assertThrows(ExistingStreamIdCollisionException::class.java) { other.saveChanges() }
        }
        assertEquals(1L, streamVersion(streamId))
    }
}

/**
 * `fetchForWriting` and `fetchForExclusiveWriting` for an aggregate built from its stream's events (#8), Marten's
 * `FetchLivePlan`, in the schema `events_fetch_live`.
 *
 * Ported from Marten 10.7.0's `EventSourcingTests/FetchForWriting/fetching_live_aggregates_for_writing.cs` by name,
 * 20 of its 33 (the base class holds the 14 the inline suite shares); the rest of the base class is the JVM's own
 * and Marten's `always_enforce_consistency.cs`.
 */
class FetchingLiveAggregatesForWritingTests : FetchingAggregatesForWritingTests("events_fetch_live", inline = false) {
    // #6094: the second fetch of a new stream writes to the action the first one started
    @Test
    fun fetch_new_stream_for_writing_twice_Guid_identifier() {
        guidStore()
        val streamId = UUID.randomUUID()

        session.events.fetchForWriting<SimpleAggregate>(streamId)
        val second = session.events.fetchForWriting<SimpleAggregate>(streamId)
        assertEquals(0L, second.currentVersion())

        session.events.append(streamId, AEvent())
        second.appendOne(BEvent())
        assertEquals(1, session.pendingChanges.streams().count { it.id() == streamId })

        session.saveChanges()

        val document = session.events.aggregateStream<SimpleAggregate>(streamId)!!
        assertEquals(1, document.aCount)
        assertEquals(1, document.bCount)
        assertEquals(2L, streamVersion(streamId))
    }

    @Test
    fun fetch_new_stream_for_writing_twice_string_identifier() {
        stringStore()
        val streamKey = UUID.randomUUID().toString()

        session.events.fetchForWriting<SimpleAggregateAsString>(streamKey)
        val second = session.events.fetchForWriting<SimpleAggregateAsString>(streamKey)
        assertEquals(0L, second.currentVersion())

        session.events.append(streamKey, AEvent())
        second.appendOne(BEvent())
        assertEquals(1, session.pendingChanges.streams().count { it.key() == streamKey })

        session.saveChanges()

        val document = session.events.aggregateStream<SimpleAggregateAsString>(streamKey)!!
        assertEquals(1, document.aCount)
        assertEquals(1, document.bCount)
        assertEquals(2L, streamVersion(streamKey))
    }

    /** The JVM's message names its own setting and overloads, as JasperFx's names .NET's. */
    @Test
    fun helpful_exception_when_id_type_is_mismatched_1() {
        stringStore()
        val streamId = UUID.randomUUID()

        val ex = assertThrows(IllegalStateException::class.java) {
            session.events.fetchForWriting<SimpleAggregateAsString>(streamId, 6)
        }
        assertTrue(ex.message!!.contains("names its streams by a string (events.streamIdentity = AS_STRING)"), ex.message)
        assertTrue(ex.message!!.contains("use the calls that take a stream key"), ex.message)
    }

    @Test
    fun helpful_exception_when_id_type_is_mismatched_2() {
        guidStore()
        val streamId = UUID.randomUUID().toString()

        val ex = assertThrows(IllegalStateException::class.java) {
            session.events.fetchForWriting<SimpleAggregateAsString>(streamId, 6)
        }
        assertTrue(ex.message!!.contains("names its streams by a UUID (events.streamIdentity = AS_GUID)"), ex.message)
        assertTrue(ex.message!!.contains("use the calls that take a UUID stream id"), ex.message)
    }

    @Test
    fun work_correctly_with_multiple_calls() {
        val store = storeOptions { options ->
            options.projections {
                it.liveStreamAggregation(SomeProjection::class.java)
                it.liveStreamAggregation(SomeOtherProjection::class.java)
            }
        }
        multipleCalls(store, store.lightweightSession().also(resources::add))
    }

    @Test
    fun work_correctly_for_multiple_calls_with_identity_map() {
        val store = storeOptions { options ->
            options.projections {
                it.liveStreamAggregation(SomeProjection::class.java)
                it.liveStreamAggregation(SomeOtherProjection::class.java)
            }
        }
        multipleCalls(store, store.identitySession().also(resources::add))
    }

    private fun multipleCalls(store: DocumentStore, writer: net.jasperfx.marten.DocumentSession) {
        val streamId = UUID.randomUUID()
        writer.events.startStream(streamId, EventA(), EventA(), EventA())
        writer.saveChanges()

        // stream version is now 3
        val otherSession = store.lightweightSession().also(resources::add)
        val firstProjection = otherSession.events.fetchForWriting<SomeProjection>(streamId)
        assertEquals(3L, firstProjection.startingVersion())
        assertEquals(3, firstProjection.aggregate()!!.version)

        // in another session, append more events
        writer.events.append(streamId, EventA(), EventA())
        writer.saveChanges()

        // stream version is now 5
        val secondProjection = otherSession.events.fetchForWriting<SomeOtherProjection>(streamId)
        assertEquals(5, secondProjection.aggregate()!!.version)

        // attempt to append: the second fetch moved the session's one action for the stream on to version 5,
        // so the save goes through, as it does in Marten
        otherSession.events.append(streamId, EventA())
        otherSession.saveChanges()
        assertEquals(6L, streamVersion(streamId))
    }

    // =========== the JVM's own

    @Test
    fun a_live_fetch_folds_the_events_with_the_projection_registered_for_the_type() {
        val store = storeOptions { it.projections { p -> p.add(QuestPartyProjection(), net.jasperfx.projections.ProjectionLifecycle.LIVE) } }
        val streamId = UUID.randomUUID()
        store.lightweightSession().use {
            it.events.startStream(streamId, MembersJoined(1, "Emond's Field", listOf("Rand", "Mat")))
            it.saveChanges()
        }

        val stream = session.events.fetchForWriting<QuestParty>(streamId)
        assertEquals(listOf("Rand", "Mat"), stream.aggregate()!!.members)
        assertEquals(1L, stream.startingVersion())
    }
}

/**
 * `fetchForWriting` and `fetchForExclusiveWriting` for an aggregate an inline projection keeps as a document (#8),
 * Marten's `FetchInlinedPlan`, in the schema `events_fetch_inline`.
 *
 * Ported from Marten 10.7.0's `EventSourcingTests/FetchForWriting/fetching_inline_aggregates_for_writing.cs` by
 * name, 22 of its 33 (the base class holds the 14 the live suite shares). Where Marten's test sets
 * `AppendMode.Quick`, this runs on the one mode the JVM has; where it reads `FetchLatest`, this loads the document.
 */
class FetchingInlineAggregatesForWritingTests : FetchingAggregatesForWritingTests("events_fetch_inline", inline = true) {
    private fun newStreamOfSix(type: Class<*>, streamId: UUID) {
        @Suppress("UNCHECKED_CAST")
        val stream = session.events.fetchForWriting(type as Class<Any>, streamId)
        assertNull(stream.aggregate())
        assertEquals(0L, stream.currentVersion())

        stream.appendOne(AEvent())
        stream.appendMany(BEvent(), BEvent(), BEvent())
        stream.appendMany(CEvent(), CEvent())
        session.saveChanges()
    }

    @Test
    fun revision_is_updated_after_quick_appending_with_IRevisioned() {
        guidStore { it.events { e -> e.useIdentityMapForAggregates(true) } }
        val streamId = UUID.randomUUID()
        newStreamOfSix(SimpleAggregate::class.java, streamId)

        val document = session.load(SimpleAggregate::class.java, streamId)!!
        assertEquals(6, document.version)
    }

    @Test
    fun revision_is_updated_after_quick_appending_with_custom_mapped_version() {
        storeOptions { options ->
            options.projections { it.snapshot(SimpleAggregate2::class.java, SnapshotLifecycle.INLINE) }
            options.document(SimpleAggregate2::class.java) { it.versionMember("version") }
            options.events { it.useIdentityMapForAggregates(true) }
        }
        val streamId = UUID.randomUUID()
        newStreamOfSix(SimpleAggregate2::class.java, streamId)

        val document = session.load(SimpleAggregate2::class.java, streamId)!!
        assertEquals(6L, document.version)
    }

    @Test
    fun fetch_new_stream_for_writing_Guid_identifier_exception_handling() {
        guidStore()
        val streamId = UUID.randomUUID()
        newStreamOfSix(SimpleAggregate::class.java, streamId)

        session.events.startStream(streamId, AEvent())
        assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }

        val document = session.events.aggregateStream<SimpleAggregate>(streamId)!!
        assertEquals(1, document.aCount)
        assertEquals(3, document.bCount)
        assertEquals(2, document.cCount)
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version_using_identity_map() {
        guidStore { it.events { e -> e.useIdentityMapForAggregates(true) } }
        val streamId = startGuidStream()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId, 6)
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())

        stream.appendOne(EEvent())
        session.saveChanges()

        // Marten reads FetchLatest here, which is another node's: the document is what it would return
        val latest = store.querySession().use { it.load(SimpleAggregate::class.java, streamId)!! }
        assertEquals(7, latest.version)
        assertEquals(1, latest.eCount)
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version_using_identity_map_immediate_sad_path() {
        guidStore { it.events { e -> e.useIdentityMapForAggregates(true) } }
        val streamId = startGuidStream()

        assertThrows(ConcurrencyException::class.java) {
            session.events.fetchForWriting<SimpleAggregate>(streamId, 5)
        }
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version_using_identity_map_sad_path_on_save_changes() {
        val store = guidStore { it.events { e -> e.useIdentityMapForAggregates(true) } }
        val streamId = startGuidStream()

        // This should be fine
        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId, 6)
        stream.appendOne(EEvent())

        // Get in between and run other events in a different session
        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamId, EEvent())
            otherSession.saveChanges()
        }

        // The version is now off
        assertThrows(ConcurrencyException::class.java) { session.saveChanges() }
    }

    @Test
    fun silently_turns_on_identity_map_for_inline_aggregates() {
        val store = guidStore { it.events { e -> e.useIdentityMapForAggregates(true) } }
        val streamId = UUID.randomUUID()
        newStreamOfSix(SimpleAggregate::class.java, streamId)

        store.lightweightSession().use { session ->
            val existing = session.events.fetchForWriting<SimpleAggregate>(streamId)

            // Should already be using the identity map
            val loadAgain = session.load(SimpleAggregate::class.java, streamId)
            assertSame(existing.aggregate(), loadAgain)

            // Append to the stream and see that the existing aggregate is changed
            existing.appendOne(AEvent())
            session.saveChanges()

            // 1 from the original version, another we just appended
            assertEquals(2, existing.aggregate()!!.aCount)
        }

        store.querySession().use { query ->
            val loadedFresh = query.load(SimpleAggregate::class.java, streamId)!!
            assertEquals(2, loadedFresh.aCount)
        }
    }

    @Test
    fun decider_pattern_snapshot_matches_event_rebuild_4509() {
        // #4509 contract: with fetchForWriting, an inline snapshot and useIdentityMapForAggregates (the default), the
        // inline projection reuses the fetched aggregate instance as the baseline it applies to. That is only correct
        // under the decider pattern: append events, do NOT mutate the handle's aggregate.
        val store = guidStore { it.events { e -> e.useIdentityMapForAggregates(true) } }
        val streamId = UUID.randomUUID()

        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, streamId, AEvent())
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(1, stream.aggregate()!!.aCount)

            // Decider pattern: decide based on the aggregate, then append events only.
            stream.appendOne(AEvent())
            session.saveChanges()
        }

        store.querySession().use { query ->
            val reloaded = query.load(SimpleAggregate::class.java, streamId)!!
            val rebuilt = query.events.aggregateStream<SimpleAggregate>(streamId)!!

            // Persisted inline snapshot agrees with the event-sourced rebuild.
            assertEquals(rebuilt.aCount, reloaded.aCount)
            assertEquals(2, reloaded.aCount)
        }
    }

    // =========== the JVM's own

    @Test
    fun without_the_identity_map_for_aggregates_a_lightweight_session_keeps_no_document_and_the_save_reads_the_snapshot() {
        val store = guidStore { it.events { e -> e.useIdentityMapForAggregates(false) } }
        val streamId = startGuidStream()

        store.lightweightSession().use { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            val fetched = stream.aggregate()!!
            // a lightweight session tracks nothing: a load reads the row again
            assertTrue(fetched !== session.load(SimpleAggregate::class.java, streamId))

            stream.appendOne(AEvent())
            session.saveChanges()
            // the save applied the event to the snapshot it read, not to the instance the handle carries
            assertEquals(1, fetched.aCount)
        }
        assertEquals(2, store.querySession().use { it.load(SimpleAggregate::class.java, streamId)!!.aCount })
    }

    @Test
    fun an_inline_fetch_reports_the_streams_version_and_the_stored_document() {
        guidStore()
        val streamId = startGuidStream()

        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        assertEquals(6L, stream.startingVersion())
        // the document's version member is read from mt_version, which a snapshot's write sets to its stream's
        assertEquals(6, stream.aggregate()!!.version)
    }
}

/**
 * What a fetch for writing and the save after it send, counted on the wire (#8), over ONE connection: a fetch is
 * one round trip whichever plan builds the aggregate, and the save is the composite and its commit. After an inline
 * fetch the save reads no snapshot: the session holds the document.
 */
class FetchForWritingRoundTripTests : StoreContext<FetchForWritingRoundTripsFixture>(FetchForWritingRoundTripsFixture::class.java) {
    private fun startLive(): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use {
            it.events.startStream(SimpleAggregate::class.java, id, AEvent(), BEvent())
            it.saveChanges()
        }
    }

    private fun startInline(): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use {
            it.events.startStream(VersionedThing::class.java, id, Started(), Moved())
            it.saveChanges()
        }
    }

    @Test
    fun a_live_fetch_is_one_round_trip_and_its_save_the_composite_and_the_commit() {
        val id = startLive()
        store.lightweightSession().use { session ->
            WireCounter().use { wire ->
                val stream = session.events.fetchForWriting<SimpleAggregate>(id)
                assertEquals(1, wire.roundTrips(), "the version and the events, in one composite:\n" + wire.messages().joinToString("\n"))
                assertEquals(2L, stream.startingVersion())
                stream.appendOne(CEvent())
            }
            WireCounter().use { wire ->
                session.saveChanges()
                assertEquals(2, wire.roundTrips(), "the composite and the COMMIT:\n" + wire.messages().joinToString("\n"))
            }
            assertEquals(2, session.requestCount)
        }
    }

    @Test
    fun an_inline_fetch_is_one_round_trip_and_its_save_reads_no_snapshot() {
        val id = startInline()
        store.lightweightSession().use { session ->
            WireCounter().use { wire ->
                val stream = session.events.fetchForWriting<VersionedThing>(id)
                assertEquals(1, wire.roundTrips(), "the version and the document, in one composite:\n" + wire.messages().joinToString("\n"))
                assertEquals(1, stream.aggregate()!!.moves)
                stream.appendOne(Moved())
            }
            WireCounter().use { wire ->
                session.saveChanges()
                assertEquals(2, wire.roundTrips(), "the composite and the COMMIT, and no read of the snapshot:\n" + wire.messages().joinToString("\n"))
            }
            assertEquals(2, session.requestCount)
        }
        store.querySession().use { query ->
            val thing = query.load(VersionedThing::class.java, id)!!
            assertEquals(2, thing.moves)
            assertEquals(3, thing.version)
        }
    }

    /**
     * The lead's condition on the exclusive fetch: it is the one case where a read-committed session holds its
     * connection between calls, and `close()` without a save gives it back.
     */
    @Test
    fun an_exclusive_fetch_is_the_one_case_where_a_read_committed_session_holds_its_connection() {
        val id = startLive()
        val connection = fixture.connection
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<SimpleAggregate>(id)
            assertFalse(connection.isCheckedOut, "a plain fetch at read committed holds nothing")
            session.events.fetchForExclusiveWriting<SimpleAggregate>(id)
            assertTrue(connection.isCheckedOut, "the lock lives as long as its transaction")
        }
        assertFalse(connection.isCheckedOut, "close() without a save gives the connection back")

        store.lightweightSession().use { session ->
            session.events.fetchForExclusiveWriting<SimpleAggregate>(id).appendOne(CEvent())
            assertTrue(connection.isCheckedOut)
            session.saveChanges()
            assertFalse(connection.isCheckedOut, "after the save the session holds nothing again")
            assertEquals(3, session.events.fetchStream(id).size)
        }
    }

    @Test
    fun a_fetch_of_a_stream_that_is_not_stored_is_one_round_trip_on_either_plan() {
        store.lightweightSession().use { session ->
            assertEquals(1, WireCounter.roundTripsOf { session.events.fetchForWriting<SimpleAggregate>(UUID.randomUUID()) })
            val stream = session.events.fetchForWriting<VersionedThing>(UUID.randomUUID()).also { assertNull(it.aggregate()) }
            stream.appendOne(Started())
            // a new stream has no snapshot to read either
            assertEquals(2, WireCounter.roundTripsOf { session.saveChanges() })
        }
    }

    @Test
    fun a_fetch_with_an_expected_version_is_one_round_trip() {
        val id = startLive()
        store.lightweightSession().use { session ->
            assertEquals(1, WireCounter.roundTripsOf { session.events.fetchForWriting<SimpleAggregate>(id, 2) })
            assertEquals(1, WireCounter.roundTripsOf {
                assertThrows(ConcurrencyException::class.java) { session.events.fetchForWriting<SimpleAggregate>(id, 1) }
            })
        }
    }

    @Test
    fun an_exclusive_fetch_is_one_round_trip_and_its_save_the_composite_and_the_commit_on_the_same_connection() {
        val live = startLive()
        val inline = startInline()
        for (fetch in listOf<(net.jasperfx.marten.DocumentSession) -> Unit>(
            { it.events.fetchForExclusiveWriting<SimpleAggregate>(live).appendOne(CEvent()) },
            { it.events.fetchForExclusiveWriting<VersionedThing>(inline).appendOne(Moved()) },
        )) {
            store.lightweightSession().use { session ->
                WireCounter().use { wire ->
                    fetch(session)
                    assertEquals(1, wire.roundTrips(), "the transaction's start travels with the two statements:\n" + wire.messages().joinToString("\n"))
                }
                WireCounter().use { wire ->
                    session.saveChanges()
                    assertEquals(2, wire.roundTrips(), "the composite and the COMMIT:\n" + wire.messages().joinToString("\n"))
                }
            }
        }
    }
}

/** The store of [FetchForWritingRoundTripTests], over one connection: one type aggregated live, one kept inline. */
/**
 * Hands out the connections of [source] and asks the driver for each one's transaction state at the moment it is
 * given back, before anything a pool would do to it.
 */
class ReturnedConnections(private val source: DataSource) : DataSource by source {
    val states = CopyOnWriteArrayList<TransactionState>()
    private val handedOut = AtomicInteger()

    /** How many connections are out now. */
    fun out(): Int = handedOut.get()

    override fun getConnection(): Connection {
        val physical = source.connection
        handedOut.incrementAndGet()
        val returnedOnce = AtomicBoolean()
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            if (method.name == "close" && returnedOnce.compareAndSet(false, true)) {
                states += physical.unwrap(BaseConnection::class.java).transactionState
                handedOut.decrementAndGet()
            }
            try {
                method.invoke(physical, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Connection
    }
}

class FetchForWritingRoundTripsFixture : StoreFixture("events_fetch_round_trips") {
    /** The one connection every session of the fixture's store works on: it says whether a session holds it. */
    val connection = SingleConnectionDataSource()

    override fun dataSource(): DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.projections { p -> p.snapshot(VersionedThing::class.java, SnapshotLifecycle.INLINE) }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
        // the store's first use of the events and of the snapshot's table checks their schema, on connections of its own
        store.lightweightSession().use { it.events.startStream(VersionedThing::class.java, UUID.randomUUID(), Started()); it.saveChanges() }
    }
}
