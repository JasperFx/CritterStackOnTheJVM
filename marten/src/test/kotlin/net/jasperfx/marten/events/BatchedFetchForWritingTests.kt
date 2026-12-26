package net.jasperfx.marten.events

import net.jasperfx.ConcurrencyException
import net.jasperfx.events.EventStream
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.StreamLockedException
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.batched
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.weasel.SqlStates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** A document loaded beside a fetch, Marten's `Target`. */
class BatchNeighbour(var id: UUID = UUID.randomUUID(), var number: Int = 0)

internal fun oneSecondSession(): SessionOptions = SessionOptions.builder().timeout(Duration.ofSeconds(1)).build()

/** The error's SQLSTATE, wherever in the causes the driver's exception is. */
internal fun sqlStateOf(e: Throwable): String? = generateSequence(e) { it.cause }.take(16).filterIsInstance<SQLException>().firstOrNull()?.sqlState

/**
 * The `_in_batch` twins of Marten's live and inline fetch-for-writing suites (#48), by name: the fetches of
 * [FetchingAggregatesForWritingTests] as items of a batch, on each plan.
 */
abstract class BatchedFetchForWritingTests(schema: String, private val inline: Boolean) : OneOffConfigurationsContext(schema) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    protected fun guidStore(configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore = storeOptions { options ->
        if (inline) options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) }
        configure(options)
    }

    protected fun stringStore(): DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        if (inline) options.projections { it.snapshot(SimpleAggregateAsString::class.java, SnapshotLifecycle.INLINE) }
    }

    protected fun sixEvents(): List<Any> = listOf(AEvent(), BEvent(), BEvent(), BEvent(), CEvent(), CEvent())

    protected fun startGuidStream(): UUID = UUID.randomUUID().also {
        session.events.startStream(SimpleAggregate::class.java, it, sixEvents())
        session.saveChanges()
    }

    protected fun startStringStream(): String = UUID.randomUUID().toString().also {
        session.events.startStream(SimpleAggregateAsString::class.java, it, sixEvents())
        session.saveChanges()
    }

    private fun EventStream<*>.appendSix() {
        appendOne(AEvent())
        appendMany(BEvent(), BEvent(), BEvent())
        appendMany(CEvent(), CEvent())
    }

    private fun assertSix(streamId: UUID, document: SimpleAggregate) {
        assertEquals(streamId, document.id)
        assertEquals(listOf(1, 3, 2), listOf(document.aCount, document.bCount, document.cCount))
    }

    private fun assertSix(streamId: String, document: SimpleAggregateAsString) {
        assertEquals(streamId, document.id)
        assertEquals(listOf(1, 3, 2), listOf(document.aCount, document.bCount, document.cCount))
    }

    @Test
    fun fetch_new_stream_for_writing_Guid_identifier_in_batch() {
        guidStore()
        val streamId = UUID.randomUUID()

        val stream = session.batched { it.fetchForWriting<SimpleAggregate>(streamId) }
        assertNull(stream.aggregate())
        assertEquals(0L, stream.currentVersion())

        stream.appendSix()
        session.saveChanges()

        assertSix(streamId, session.events.aggregateStream<SimpleAggregate>(streamId)!!)
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_in_batch() {
        guidStore()
        val streamId = startGuidStream()
        val before = BatchNeighbour(number = 1)
        val after = BatchNeighbour(number = 2)
        session.store(before, after)
        session.saveChanges()

        val batch = session.createBatchQuery()
        val first = batch.load(BatchNeighbour::class.java, before.id)
        val item = batch.events.fetchForWriting<SimpleAggregate>(streamId)
        val second = batch.load(BatchNeighbour::class.java, after.id)
        batch.execute()

        assertEquals(1, first.get()!!.number)
        assertEquals(2, second.get()!!.number)
        assertEquals(6L, item.get().currentVersion())
        assertSix(streamId, item.get().aggregate()!!)
    }

    @Test
    fun fetch_new_stream_for_writing_string_identifier_in_batch() {
        stringStore()
        val streamId = UUID.randomUUID().toString()

        val stream = session.batched { it.fetchForWriting<SimpleAggregateAsString>(streamId) }
        assertNull(stream.aggregate())
        assertEquals(0L, stream.currentVersion())

        stream.appendSix()
        session.saveChanges()

        assertSix(streamId, session.events.aggregateStream<SimpleAggregateAsString>(streamId)!!)
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier_in_batch() {
        stringStore()
        val streamId = startStringStream()

        val stream = session.batched { it.fetchForWriting<SimpleAggregateAsString>(streamId) }
        assertEquals(6L, stream.currentVersion())
        assertSix(streamId, stream.aggregate()!!)
    }

    @Test
    fun fetch_existing_stream_exclusively_happy_path_for_writing_Guid_identifier_in_batch() {
        guidStore()
        val streamId = startGuidStream()

        val stream = session.batched { it.fetchForExclusiveWriting<SimpleAggregate>(streamId) }
        assertEquals(6L, stream.currentVersion())
        assertSix(streamId, stream.aggregate()!!)
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version_in_batch() {
        guidStore()
        val streamId = startGuidStream()

        val stream = session.batched { it.fetchForWriting<SimpleAggregate>(streamId, 6) }
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())

        stream.appendOne(EEvent())
        session.saveChanges()
        assertEquals(7L, rows.streamVersion(streamId))
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version_immediate_sad_path_in_batch() {
        guidStore()
        val streamId = startGuidStream()

        val batch = session.createBatchQuery()
        batch.events.fetchForWriting<SimpleAggregate>(streamId, 5)
        val ex = assertThrows(ConcurrencyException::class.java) { batch.execute() }
        assertEquals("Expected the existing version to be 5, but was 6", ex.message)
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version_sad_path_on_save_changes_in_batch() {
        val store = guidStore()
        val streamId = startGuidStream()

        // This should be fine
        val stream = session.batched { it.fetchForWriting<SimpleAggregate>(streamId, 6) }
        stream.appendOne(EEvent())

        // Get in between and run other events in a different session
        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamId, EEvent())
            otherSession.saveChanges()
        }

        // The version is now off
        assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier_with_expected_version_in_batch() {
        stringStore()
        val streamId = startStringStream()

        val stream = session.batched { it.fetchForWriting<SimpleAggregateAsString>(streamId, 6) }
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())

        stream.appendOne(EEvent())
        session.saveChanges()
        assertEquals(7L, rows.streamVersion(streamId))
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier_with_expected_version_immediate_sad_path_in_batch() {
        stringStore()
        val streamId = startStringStream()

        val batch = session.createBatchQuery()
        batch.events.fetchForWriting<SimpleAggregateAsString>(streamId, 5)
        assertThrows(ConcurrencyException::class.java) { batch.execute() }
    }

    @Test
    fun fetch_existing_stream_for_writing_string_identifier_with_expected_version_sad_path_on_save_changes_in_batch() {
        val store = stringStore()
        val streamId = startStringStream()

        val stream = session.batched { it.fetchForWriting<SimpleAggregateAsString>(streamId, 6) }
        stream.appendOne(EEvent())
        store.lightweightSession().use { otherSession ->
            otherSession.events.append(streamId, EEvent())
            otherSession.saveChanges()
        }

        assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
    }

    // =========== the JVM's own

    @Test
    fun two_streams_and_the_latest_of_a_third_in_one_batch_are_one_round_trip() {
        val store = guidStore()
        val (one, two, three) = List(3) { startGuidStream() }
        store.lightweightSession().use { session ->
            val batch = session.createBatchQuery()
            val first = batch.events.fetchForWriting<SimpleAggregate>(one)
            val second = batch.events.fetchForWriting<SimpleAggregate>(two, 6)
            val latest = batch.events.fetchLatest<SimpleAggregate>(three)
            WireCounter().use { wire ->
                batch.execute()
                assertEquals(1, wire.roundTrips(), wire.messages().joinToString("\n"))
            }
            assertSix(one, first.get().aggregate()!!)
            assertSix(two, second.get().aggregate()!!)
            assertSix(three, latest.get()!!)

            first.get().appendOne(AEvent())
            second.get().appendOne(AEvent())
            session.saveChanges()
        }
        assertEquals(listOf<Long?>(7, 7, 6), listOf(one, two, three).map { rows.streamVersion(it) })
    }
}

/** Marten's `fetching_live_aggregates_for_writing`: the batched fetches of an aggregate built from the stream's events. */
class BatchedLiveFetchForWritingTests : BatchedFetchForWritingTests("events_fetch_live_batch", inline = false)

/** Marten's `fetching_inline_aggregates_for_writing`: the batched fetches of an aggregate an inline projection keeps. */
class BatchedInlineFetchForWritingTests : BatchedFetchForWritingTests("events_fetch_inline_batch", inline = true) {
    private fun newStreamOfSix(type: Class<*>, streamId: UUID) {
        val stream = session.batched { it.fetchForWriting(type, streamId) }
        assertNull(stream.aggregate())
        stream.appendMany(sixEvents())
        session.saveChanges()
    }

    @Test
    fun revision_is_updated_after_quick_appending_with_IRevisioned_in_batch() {
        guidStore { it.events { e -> e.useIdentityMapForAggregates(true) } }
        val streamId = UUID.randomUUID()
        newStreamOfSix(SimpleAggregate::class.java, streamId)
        assertEquals(6, session.load(SimpleAggregate::class.java, streamId)!!.version)
    }

    @Test
    fun revision_is_updated_after_quick_appending_with_custom_mapped_version_in_batch() {
        storeOptions { options ->
            options.projections { it.snapshot(SimpleAggregate2::class.java, SnapshotLifecycle.INLINE) }
            options.document(SimpleAggregate2::class.java) { it.versionMember("version") }
            options.events { it.useIdentityMapForAggregates(true) }
        }
        val streamId = UUID.randomUUID()
        newStreamOfSix(SimpleAggregate2::class.java, streamId)
        assertEquals(6L, session.load(SimpleAggregate2::class.java, streamId)!!.version)
    }

    @Test
    fun fetch_new_stream_for_writing_Guid_identifier_exception_handling_in_batch() {
        guidStore()
        val streamId = UUID.randomUUID()
        newStreamOfSix(SimpleAggregate::class.java, streamId)

        session.events.startStream(streamId, AEvent())
        assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        assertEquals(3, session.events.aggregateStream<SimpleAggregate>(streamId)!!.bCount)
    }

    @Test
    fun fetch_existing_stream_for_writing_Guid_identifier_with_expected_version_using_identity_map_immediate_sad_path_in_batch() {
        guidStore { it.events { e -> e.useIdentityMapForAggregates(true) } }
        val streamId = startGuidStream()

        val batch = session.createBatchQuery()
        batch.events.fetchForWriting<SimpleAggregate>(streamId, 5)
        assertThrows(ConcurrencyException::class.java) { batch.execute() }
    }
}

/**
 * Marten's `batched_exclusive_fetch_holds_the_stream_lock`, `batched_exclusive_fetch_followups` and
 * `batched_exclusive_fetch_reports_a_locked_stream` (#48). The test run's data source opens a connection for each
 * session, the "unpooled" condition the first two are written for. Their rows on an asynchronous snapshot wait for
 * `daemon-core`; the test of a cancelled execute has no counterpart: a batch takes no cancellation token.
 */
class BatchedExclusiveFetchTests : OneOffConfigurationsContext("events_batched_exclusive_fetch") {
    private fun store(lifecycle: ProjectionLifecycle, configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore = storeOptions { options ->
        if (lifecycle == ProjectionLifecycle.INLINE) options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) }
        configure(options)
    }

    private fun start(vararg events: Any): UUID = UUID.randomUUID().also {
        session.events.startStream(SimpleAggregate::class.java, it, *events)
        session.saveChanges()
    }

    private fun DocumentSession.exclusively(streamId: UUID): EventStream<SimpleAggregate> =
        batched { it.fetchForExclusiveWriting<SimpleAggregate>(streamId) }

    private fun assertLocked(store: DocumentStore, streamId: Any) = store.lightweightSession(oneSecondSession()).use { other ->
        assertThrows(StreamLockedException::class.java) {
            if (streamId is UUID) other.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
            else other.events.fetchForExclusiveWriting<SimpleAggregateAsString>(streamId)
        }
    }

    @ParameterizedTest
    @EnumSource(value = ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun the_lock_is_held_after_the_batch_executes_on_a_fresh_connection(lifecycle: ProjectionLifecycle) {
        val store = store(lifecycle)
        val streamId = start(AEvent(), BEvent())

        store.lightweightSession().use { holder ->
            val stream = holder.exclusively(streamId)
            assertEquals(2L, stream.currentVersion())
            assertLocked(store, streamId)

            // The transaction that holds the lock is the one the save commits: the append lands and the stream is free
            stream.appendOne(CEvent())
            holder.saveChanges()
        }
        store.lightweightSession().use { assertEquals(3L, it.events.fetchForExclusiveWriting<SimpleAggregate>(streamId).currentVersion()) }
    }

    @Test
    fun both_locks_are_held_when_one_batch_fetches_two_streams_exclusively() {
        val store = store(ProjectionLifecycle.INLINE)
        val first = start(AEvent())
        val second = start(BEvent())

        store.lightweightSession().use { holder ->
            val batch = holder.createBatchQuery()
            val one = batch.events.fetchForExclusiveWriting<SimpleAggregate>(first)
            val two = batch.events.fetchForExclusiveWriting<SimpleAggregate>(second)
            batch.execute()
            assertEquals(1L, one.get().currentVersion())
            assertEquals(1L, two.get().currentVersion())
            assertLocked(store, first)
            assertLocked(store, second)
        }
    }

    @Test
    fun the_lock_is_held_for_a_string_identified_stream() {
        val store = storeOptions { options ->
            options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
            options.projections { it.snapshot(SimpleAggregateAsString::class.java, SnapshotLifecycle.INLINE) }
        }
        val streamId = UUID.randomUUID().toString()
        session.events.startStream(SimpleAggregateAsString::class.java, streamId, AEvent(), BEvent())
        session.saveChanges()

        store.lightweightSession().use { holder ->
            val stream = holder.batched { it.fetchForExclusiveWriting<SimpleAggregateAsString>(streamId) }
            assertEquals(2L, stream.currentVersion())
            assertLocked(store, streamId)
            stream.appendOne(CEvent())
            holder.saveChanges()
        }
        store.lightweightSession().use { assertEquals(3L, it.events.fetchForExclusiveWriting<SimpleAggregateAsString>(streamId).currentVersion()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun a_mixed_batch_works_and_keeps_the_lock(exclusiveFirst: Boolean) {
        val store = store(ProjectionLifecycle.INLINE)
        val streamId = start(AEvent())
        val otherId = start(BEvent())

        store.lightweightSession().use { session ->
            val batch = session.createBatchQuery()
            val early = if (exclusiveFirst) batch.events.fetchForExclusiveWriting<SimpleAggregate>(streamId) else null
            val other = batch.events.fetchForWriting<SimpleAggregate>(otherId)
            val exclusive = early ?: batch.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
            batch.execute()

            assertEquals(1, other.get().aggregate()!!.bCount)
            val locked = exclusive.get()
            assertEquals(1, locked.aggregate()!!.aCount)

            store.lightweightSession().use { second ->
                val blocked = CompletableFuture.supplyAsync { second.events.fetchForExclusiveWriting<SimpleAggregate>(streamId) }
                Thread.sleep(750)
                assertFalse(blocked.isDone)

                locked.appendOne(CEvent())
                session.saveChanges()
                assertEquals(1, blocked.get(10, TimeUnit.SECONDS).aggregate()!!.cCount)
            }
        }
    }

    // ---- batched_exclusive_fetch_reports_a_locked_stream: the assertions are on execute(), which completes no item

    private fun lockable(lifecycle: ProjectionLifecycle): DocumentStore = store(lifecycle) { it.commandTimeout(Duration.ofSeconds(1)) }

    @ParameterizedTest
    @EnumSource(value = ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun an_exclusive_fetch_of_a_locked_stream_throws_stream_locked(lifecycle: ProjectionLifecycle) {
        val store = lockable(lifecycle)
        val streamId = start(AEvent(), BEvent())
        store.lightweightSession().use { holder ->
            holder.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
            store.lightweightSession().use { other ->
                val batch = other.createBatchQuery()
                val item = batch.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
                val ex = assertThrows(StreamLockedException::class.java) { batch.execute() }
                assertTrue(ex.message!!.contains(streamId.toString()), ex.message)
                assertEquals(streamId, ex.streamId())
                assertThrows(IllegalStateException::class.java) { item.get() }
            }
        }
    }

    @Test
    fun an_exclusive_fetch_after_another_item_throws_stream_locked() {
        val store = lockable(ProjectionLifecycle.INLINE)
        val streamId = start(AEvent(), BEvent())
        store.lightweightSession().use { holder ->
            holder.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
            store.lightweightSession().use { other ->
                val batch = other.createBatchQuery()
                batch.load(SimpleAggregate::class.java, streamId)
                batch.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
                val ex = assertThrows(StreamLockedException::class.java) { batch.execute() }
                assertTrue(ex.message!!.contains(streamId.toString()), ex.message)
            }
        }
    }

    @Test
    fun a_slow_query_in_the_same_batch_stays_a_command_exception() {
        val store = lockable(ProjectionLifecycle.INLINE)
        val streamId = start(AEvent(), BEvent())
        store.lightweightSession().use { session ->
            val batch = session.createBatchQuery()
            batch.query(String::class.java, "select pg_sleep(3)::text")
            batch.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
            // a read lets the driver's exception through on the JVM; what matters is that it blames no stream
            val ex = assertThrows(Exception::class.java) { batch.execute() }
            assertFalse(ex is StreamLockedException, ex.toString())
            assertEquals(SqlStates.QUERY_CANCELED, sqlStateOf(ex))
        }
    }

    // =========== the JVM's own

    @Test
    fun a_batch_of_exclusive_fetches_refused_by_a_lock_leaves_no_transaction_behind() {
        val store = lockable(ProjectionLifecycle.LIVE)
        val held = start(AEvent())
        val free = start(AEvent())
        store.lightweightSession().use { holder ->
            holder.events.fetchForExclusiveWriting<SimpleAggregate>(held)
            store.lightweightSession().use { other ->
                val batch = other.createBatchQuery()
                batch.events.fetchForExclusiveWriting<SimpleAggregate>(free)
                batch.events.fetchForExclusiveWriting<SimpleAggregate>(held)
                val ex = assertThrows(StreamLockedException::class.java) { batch.execute() }
                assertTrue(ex.message!!.contains(held.toString()), "either stream may be the locked one: ${ex.message}")
            }
            // the refused session gave its own lock back
            store.lightweightSession().use { assertEquals(1L, it.events.fetchForExclusiveWriting<SimpleAggregate>(free).currentVersion()) }
        }
    }
}

/** Marten's `BatchReadAggregate` and `BatchReadStringAggregate`. */
class BatchReadEvent

@Aggregate
class BatchReadAggregate {
    var id: UUID = UUID(0L, 0L)
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: BatchReadEvent) { count++ }
}

@Aggregate
class BatchReadStringAggregate {
    var id: String = ""
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: BatchReadEvent) { count++ }
}

/**
 * Marten's `native_batch_reads`, the `fetch_many_for_writing_*` facts (#48), each for an inline snapshot, as there,
 * and for an aggregate built live. The one over an asynchronous snapshot waits for `daemon-core`.
 */
class FetchManyForWritingTests : OneOffConfigurationsContext("events_fetch_many") {
    private fun guidStore(lifecycle: ProjectionLifecycle = ProjectionLifecycle.INLINE): DocumentStore = storeOptions { options ->
        if (lifecycle == ProjectionLifecycle.INLINE) options.projections { it.snapshot(BatchReadAggregate::class.java, SnapshotLifecycle.INLINE) }
    }

    private fun stringStore(): DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING) }
        options.projections { it.snapshot(BatchReadStringAggregate::class.java, SnapshotLifecycle.INLINE) }
    }

    private fun start(events: Int = 1): UUID = UUID.randomUUID().also {
        session.events.startStream(BatchReadAggregate::class.java, it, List(events) { BatchReadEvent() })
        session.saveChanges()
    }

    @ParameterizedTest
    @EnumSource(value = ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun fetch_many_for_writing_makes_one_round_trip(lifecycle: ProjectionLifecycle) {
        val store = guidStore(lifecycle)
        val ids = List(10) { UUID.randomUUID() }
        for (id in ids) session.events.startStream(BatchReadAggregate::class.java, id, BatchReadEvent())
        session.saveChanges()

        store.lightweightSession().use { session ->
            WireCounter().use { wire ->
                val streams = session.events.fetchManyForWriting<BatchReadAggregate>(ids)
                assertEquals(ids.size, streams.size)
                assertEquals(1, wire.roundTrips(), wire.messages().joinToString("\n"))
            }
            assertEquals(1, session.requestCount)
        }
    }

    @ParameterizedTest
    @EnumSource(value = ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun fetch_many_for_writing_returns_one_handle_per_id_in_order(lifecycle: ProjectionLifecycle) {
        val store = guidStore(lifecycle)
        val existing = start()
        val missing = UUID.randomUUID()
        val other = start(events = 2)

        store.lightweightSession().use { session ->
            val streams = session.events.fetchManyForWriting<BatchReadAggregate>(listOf(missing, other, existing))
            assertEquals(listOf(missing, other, existing), streams.map { it.id() })
            assertEquals(listOf(null, 2, 1), streams.map { it.aggregate()?.count })
            assertEquals(listOf(0L, 2L, 1L), streams.map { it.startingVersion() })
        }
    }

    @ParameterizedTest
    @EnumSource(value = ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun fetch_many_for_writing_commits_appends_to_every_handle(lifecycle: ProjectionLifecycle) {
        val store = guidStore(lifecycle)
        val first = start()
        val second = UUID.randomUUID()

        store.lightweightSession().use { session ->
            // the second does not exist yet: a new stream must be appendable through a handle too
            val streams = session.events.fetchManyForWriting<BatchReadAggregate>(listOf(first, second))
            streams[0].appendOne(BatchReadEvent())
            streams[1].appendOne(BatchReadEvent())
            session.saveChanges()
        }

        store.lightweightSession().use { query ->
            assertEquals(2, query.events.fetchLatest<BatchReadAggregate>(first)!!.count)
            assertEquals(1, query.events.fetchLatest<BatchReadAggregate>(second)!!.count)
        }
    }

    @Test
    fun fetch_many_for_writing_by_key_returns_one_handle_per_key_in_order() {
        val store = stringStore()
        session.events.startStream(BatchReadStringAggregate::class.java, "stream-one", BatchReadEvent())
        session.saveChanges()

        store.lightweightSession().use { session ->
            val streams = session.events.fetchManyForWriting<BatchReadStringAggregate>(listOf("stream-missing", "stream-one"))
            assertEquals(listOf("stream-missing", "stream-one"), streams.map { it.key() })
            assertNull(streams[0].aggregate())
            assertNotNull(streams[1].aggregate())
        }
    }

    @Test
    fun fetch_many_for_writing_guards_each_stream_on_its_own_version() {
        val store = guidStore()
        val contended = start()
        val untouched = start()

        store.lightweightSession().use { session ->
            val streams = session.events.fetchManyForWriting<BatchReadAggregate>(listOf(contended, untouched))

            // A rival moves one of the two streams on after the handles were taken.
            store.lightweightSession().use { rival ->
                rival.events.append(contended, BatchReadEvent())
                rival.saveChanges()
            }

            // The untouched stream is not guarded by the contended one's version, so this commits.
            streams[1].appendOne(BatchReadEvent())
            session.saveChanges()

            // and the contended one by its own, once its handle is taken into the session's next save
            streams[0].tryFastForwardVersion()
            streams[0].appendOne(BatchReadEvent())
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        }
        assertEquals(2, store.querySession().use { it.load(BatchReadAggregate::class.java, untouched)!!.count })
    }

    @Test
    fun fetch_many_for_writing_rejects_a_repeated_id() {
        guidStore()
        val id = UUID.randomUUID()
        val ex = assertThrows(IllegalArgumentException::class.java) {
            session.events.fetchManyForWriting<BatchReadAggregate>(listOf(id, UUID.randomUUID(), id))
        }
        assertTrue(ex.message!!.contains("more than once"), ex.message)
    }

    @Test
    fun fetch_many_for_writing_rejects_a_repeated_key() {
        stringStore()
        assertThrows(IllegalArgumentException::class.java) {
            session.events.fetchManyForWriting<BatchReadStringAggregate>(listOf("a", "b", "a"))
        }
    }

    @Test
    fun fetch_many_for_writing_with_no_ids_returns_no_handles_and_makes_no_round_trip() {
        guidStore()
        start()
        WireCounter().use { wire ->
            assertTrue(session.events.fetchManyForWriting<BatchReadAggregate>(emptyList<UUID>()).isEmpty())
            assertTrue(session.events.fetchManyForWriting<BatchReadAggregate>(emptyList<String>()).isEmpty())
            assertEquals(0, wire.roundTrips())
        }
    }

    // =========== the JVM's own

    /**
     * A round trip carries at most 255 statements (weasel's page) and a fetch is two, so 127 streams are the most one
     * round trip fetches: this many take three, where fetching them one at a time would take three hundred.
     */
    @ParameterizedTest
    @EnumSource(value = ProjectionLifecycle::class, names = ["INLINE", "LIVE"])
    fun three_hundred_streams_are_fetched_in_order(lifecycle: ProjectionLifecycle) {
        val store = guidStore(lifecycle)
        val ids = List(300) { UUID.randomUUID() }
        for (id in ids) session.events.startStream(BatchReadAggregate::class.java, id, BatchReadEvent())
        session.saveChanges()

        store.lightweightSession().use { session ->
            WireCounter().use { wire ->
                val streams = session.events.fetchManyForWriting<BatchReadAggregate>(ids)
                assertEquals(ids, streams.map { it.id() })
                assertTrue(streams.all { it.aggregate()!!.count == 1 && it.currentVersion() == 1L })
                assertEquals(3, wire.roundTrips(), "600 statements are three pages")
            }
        }
    }

    @Test
    fun a_null_id_and_an_empty_one_are_refused_before_anything_is_sent() {
        guidStore()
        start()
        WireCounter().use { wire ->
            assertThrows(IllegalArgumentException::class.java) { session.events.fetchManyForWriting<BatchReadAggregate>(listOf(UUID.randomUUID(), null)) }
            assertThrows(IllegalArgumentException::class.java) { session.events.fetchManyForWriting<BatchReadAggregate>(listOf(UUID(0L, 0L))) }
            assertThrows(IllegalStateException::class.java) { session.events.fetchManyForWriting<BatchReadAggregate>(listOf("a key")) }
            assertEquals(0, wire.roundTrips())
        }
        // and the session is as it was
        assertEquals(1, session.events.fetchManyForWriting<BatchReadAggregate>(listOf(UUID.randomUUID())).size)
    }
}
