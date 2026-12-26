package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventStream
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionHandler
import net.jasperfx.marten.compliance.batched
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.weasel.CallerOwnedTransaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.sql.Connection
import java.util.UUID

class VersionedGuy(var id: UUID = UUID(0L, 0L), var aCount: Int = 0, var version: Long = 0)

/** Marten's `ProjectionWithVersions`: what it records in `RaiseSideEffects` is recorded here as the events are applied. */
class ProjectionWithVersions : SingleStreamProjection<VersionedGuy, UUID, Any>() {
    val versionsSeen = ArrayList<Long>()

    override fun evolve(snapshot: VersionedGuy?, id: UUID, event: EventEnvelope<out Any>): VersionedGuy? {
        versionsSeen.add(event.version())
        return (snapshot ?: VersionedGuy(id)).also { it.aCount++ }
    }
}

class UnrelatedDoc(var id: UUID = UUID(0L, 0L), var note: String = "")

/**
 * What a handle of a fetch for writing does after its save, what an inline projection sees of its events, and
 * `writeToAggregate` (#48), under each append mode: Marten's `try_fast_forward_version`,
 * `fetch_for_writing_and_projection_metadata_for_inline_projections` and `write_to_aggregate`, by name. Marten writes
 * each `write_to_aggregate` test once with a lambda and once with an asynchronous one; the JVM has the one form.
 */
abstract class FetchHandleTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {

    // =========== Marten: FetchForWriting/try_fast_forward_version.cs

    private fun snapshotStore(): DocumentStore =
        storeOptions { options -> options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) } }

    private fun assertLetters(streamId: UUID, a: Int, b: Int, c: Int) {
        val folded = session.events.aggregateStream<SimpleAggregate>(streamId)!!
        assertEquals(listOf(a, b, c), listOf(folded.aCount, folded.bCount, folded.cCount))
        // and the snapshot the saves kept is the same
        store.querySession().use { query ->
            val stored = query.load(SimpleAggregate::class.java, streamId)!!
            assertEquals(listOf(a, b, c), listOf(stored.aCount, stored.bCount, stored.cCount))
        }
    }

    @Test
    fun does_no_harm_event_when_called_early() {
        snapshotStore()
        val streamId = UUID.randomUUID()
        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        // fine to call on a brand new stream even though it does nothing
        stream.tryFastForwardVersion()
        stream.appendOne(AEvent())
        stream.appendMany(BEvent(), BEvent(), BEvent())
        stream.appendMany(CEvent(), CEvent())
        session.saveChanges()
        assertLetters(streamId, 1, 3, 2)
    }

    @Test
    fun append_successfully_after_initial_save_changes_async() {
        snapshotStore()
        val streamId = UUID.randomUUID()
        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        stream.appendOne(AEvent())
        stream.appendMany(BEvent(), BEvent(), BEvent())
        stream.appendMany(CEvent(), CEvent())
        session.saveChanges()

        // move the expected version on now that the first batch is committed
        stream.tryFastForwardVersion()
        stream.appendOne(AEvent())
        stream.appendOne(AEvent())
        session.saveChanges()
        assertLetters(streamId, 3, 3, 2)
    }

    @Test
    fun append_multiple_times() {
        snapshotStore()
        val streamId = UUID.randomUUID()
        val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
        for ((index, event) in listOf(AEvent(), BEvent(), CEvent()).withIndex()) {
            stream.tryFastForwardVersion()
            assertEquals(index.toLong(), stream.startingVersion())
            stream.appendOne(event)
            session.saveChanges()
        }
        assertLetters(streamId, 1, 1, 1)
    }

    // =========== Marten: FetchForWriting/fetch_for_writing_and_projection_metadata_for_inline_projections.cs

    private fun versionsStore(): ProjectionWithVersions {
        val projection = ProjectionWithVersions()
        storeOptions { options ->
            options.projections { it.add(projection, ProjectionLifecycle.INLINE) }
            options.registerDocumentType(UnrelatedDoc::class.java)
        }
        return projection
    }

    private fun startFour(): UUID = UUID.randomUUID().also {
        session.events.startStream(VersionedGuy::class.java, it, AEvent(), BEvent(), CEvent(), DEvent())
        session.saveChanges()
    }

    @Test
    fun can_use_version_metadata_on_new_stream() {
        val projection = versionsStore()
        session.events.fetchForWriting<VersionedGuy>(UUID.randomUUID()).appendMany(AEvent(), BEvent(), CEvent(), DEvent())
        session.saveChanges()
        assertEquals(listOf(1L, 2L, 3L, 4L), projection.versionsSeen)
    }

    @Test
    fun can_use_version_metadata_on_start_stream() {
        val projection = versionsStore()
        startFour()
        assertEquals(listOf(1L, 2L, 3L, 4L), projection.versionsSeen)
    }

    @Test
    fun can_use_version_metadata_on_existing_stream() {
        val projection = versionsStore()
        val streamId = startFour()
        projection.versionsSeen.clear()
        session.events.fetchForWriting<VersionedGuy>(streamId).appendMany(AEvent(), BEvent(), BEvent(), DEvent())
        session.saveChanges()
        assertEquals(listOf(5L, 6L, 7L, 8L), projection.versionsSeen)
    }

    @Test
    fun can_use_version_metadata_on_existing_stream_with_expected_version() {
        val projection = versionsStore()
        val streamId = startFour()
        projection.versionsSeen.clear()
        session.events.fetchForWriting<VersionedGuy>(streamId, 4).appendMany(AEvent(), BEvent(), BEvent(), DEvent())
        session.saveChanges()
        assertEquals(listOf(5L, 6L, 7L, 8L), projection.versionsSeen)
    }

    // marten#4481: the stream fetched and not appended to went through the inline projection, and an insert of
    // another document in the same save failed over a version nobody had changed
    @Test
    fun fetch_for_writing_without_appending_does_not_block_unrelated_inserts() {
        versionsStore()
        val streamId = startFour()
        store.lightweightSession().use { session ->
            session.events.fetchForWriting<VersionedGuy>(streamId)
            session.store(UnrelatedDoc(streamId, "no new events"))
            session.saveChanges()
        }
        store.querySession().use { assertEquals("no new events", it.load(UnrelatedDoc::class.java, streamId)!!.note) }
    }

    // =========== Marten: Aggregation/write_to_aggregate.cs

    private fun sixLetters(): List<Any> = listOf(AEvent(), BEvent(), BEvent(), BEvent(), CEvent(), CEvent())

    private fun guidStream(): UUID = UUID.randomUUID().also {
        storeOptions { }
        session.events.startStream(SimpleAggregate::class.java, it, sixLetters())
        session.saveChanges()
    }

    private fun stringStream(): String = UUID.randomUUID().toString().also {
        storeOptions { options -> options.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) } }
        session.events.startStream(SimpleAggregateAsString::class.java, it, sixLetters())
        session.saveChanges()
    }

    private fun appendAnE(stream: EventStream<*>) {
        assertNotNull(stream.aggregate())
        assertEquals(6L, stream.currentVersion())
        stream.appendOne(EEvent())
    }

    @Test
    fun write_to_Guid_aggregate_happy_path() {
        val streamId = guidStream()
        session.events.writeToAggregate<SimpleAggregate>(streamId) { appendAnE(it) }
        assertEquals(1, session.events.aggregateStream<SimpleAggregate>(streamId)!!.eCount)
    }

    @Test
    fun write_exclusive_to_Guid_aggregate_happy_path() {
        val streamId = guidStream()
        session.events.writeExclusivelyToAggregate<SimpleAggregate>(streamId) { appendAnE(it) }
        assertEquals(1, session.events.aggregateStream<SimpleAggregate>(streamId)!!.eCount)
    }

    @Test
    fun write_to_Guid_aggregate_happy_path_with_expected_version() {
        val streamId = guidStream()
        session.events.writeToAggregate(SimpleAggregate::class.java, streamId, 6) { appendAnE(it) }
        assertEquals(1, session.events.aggregateStream<SimpleAggregate>(streamId)!!.eCount)
    }

    @Test
    fun write_to_string_aggregate_happy_path() {
        val streamKey = stringStream()
        session.events.writeToAggregate<SimpleAggregateAsString>(streamKey) { appendAnE(it) }
        assertEquals(1, session.events.aggregateStream<SimpleAggregateAsString>(streamKey)!!.eCount)
    }

    @Test
    fun write_exclusively_to_string_aggregate_happy_path() {
        val streamKey = stringStream()
        session.events.writeExclusivelyToAggregate<SimpleAggregateAsString>(streamKey) { appendAnE(it) }
        assertEquals(1, session.events.aggregateStream<SimpleAggregateAsString>(streamKey)!!.eCount)
    }

    @Test
    fun write_to_string_aggregate_happy_path_with_expected_version() {
        val streamKey = stringStream()
        session.events.writeToAggregate(SimpleAggregateAsString::class.java, streamKey, 6) { appendAnE(it) }
        assertEquals(1, session.events.aggregateStream<SimpleAggregateAsString>(streamKey)!!.eCount)
    }
}

class FetchHandleTests : FetchHandleTestsBase("events_fetch_handle", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)
class QuickFetchHandleTests : FetchHandleTestsBase("events_fetch_handle_quick", EventAppendMode.QUICK)

/**
 * A fetch in a transaction the caller owns leaves it to the caller: Marten's
 * `Bug_5611_fetch_must_not_commit_a_caller_owned_transaction` (#48), by name, for the two lifecycles there are (the
 * bug was the `Async` plan's). A caller's transaction reaches a session through the pipeline here. An ambient
 * `TransactionScope` and a transaction begun on the session have no counterpart.
 */
class CallerOwnedTransactionFetchTests : OneOffConfigurationsContext("events_fetch_caller_owned") {
    private fun inCallersTransaction(lifecycle: ProjectionLifecycle, isolation: Int = Connection.TRANSACTION_READ_COMMITTED,
                                     body: (DocumentSession, UUID, UUID) -> Unit) {
        storeOptions { options ->
            if (lifecycle == ProjectionLifecycle.INLINE) options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) }
        }
        val streamId = UUID.randomUUID()
        val marker = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), CEvent())
        session.store(QuestNote(UUID.randomUUID(), "creates the table"))
        session.saveChanges()

        val pipeline = CommandPipeline.builder(store).build()
        dataSource().connection.use { connection ->
            connection.autoCommit = false
            connection.transactionIsolation = isolation
            pipeline.execute(streamId, SessionHandler<UUID, Unit> { id, session -> body(session, id, marker) }, CallerOwnedTransaction(connection))
            assertFalse(connection.isClosed)
            // what the caller's transaction wrote is there for the caller, and gone once the caller rolls it back
            connection.rollback()
        }
        store.querySession().use { assertNull(it.load(QuestNote::class.java, marker)) }
    }

    private fun assertStored(stream: EventStream<SimpleAggregate>) {
        assertEquals(3L, stream.startingVersion())
        val aggregate = stream.aggregate()!!
        assertEquals(listOf(1, 1, 1), listOf(aggregate.aCount, aggregate.bCount, aggregate.cCount))
    }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun an_external_transaction_survives_a_fetch_that_follows_a_write(lifecycle: ProjectionLifecycle) =
        inCallersTransaction(lifecycle) { session, streamId, marker ->
            session.store(QuestNote(marker, "should be rolled back"))
            session.saveChanges()
            assertStored(session.events.fetchForWriting<SimpleAggregate>(streamId))
        }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun an_external_transaction_survives_a_fetch_that_precedes_any_write(lifecycle: ProjectionLifecycle) =
        inCallersTransaction(lifecycle) { session, streamId, marker ->
            assertStored(session.events.fetchForWriting<SimpleAggregate>(streamId))
            session.store(QuestNote(marker, "should be rolled back"))
            session.saveChanges()
        }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun an_exclusive_fetch_leaves_the_transaction_to_the_caller_too(lifecycle: ProjectionLifecycle) =
        inCallersTransaction(lifecycle) { session, streamId, marker ->
            assertStored(session.events.fetchForExclusiveWriting<SimpleAggregate>(streamId))
            session.store(QuestNote(marker, "should be rolled back"))
            session.saveChanges()
        }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun the_batched_fetch_respects_a_caller_owned_transaction_too(lifecycle: ProjectionLifecycle) =
        inCallersTransaction(lifecycle) { session, streamId, marker ->
            assertStored(session.batched { it.fetchForWriting<SimpleAggregate>(streamId) })
            session.store(QuestNote(marker, "should be rolled back"))
            session.saveChanges()
        }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun a_batched_fetch_inside_a_caller_owned_transaction_need_not_be_first(lifecycle: ProjectionLifecycle) =
        inCallersTransaction(lifecycle) { session, streamId, _ ->
            val batch = session.createBatchQuery()
            batch.load(QuestNote::class.java, UUID.randomUUID())
            val stream = batch.events.fetchForWriting<SimpleAggregate>(streamId)
            batch.execute()
            assertStored(stream.get())
        }

    @ParameterizedTest
    @EnumSource(ProjectionLifecycle::class, names = ["LIVE", "INLINE"])
    fun a_caller_at_repeatable_read_gets_one_snapshot_without_marten_emitting_anything(lifecycle: ProjectionLifecycle) =
        inCallersTransaction(lifecycle, Connection.TRANSACTION_REPEATABLE_READ) { session, streamId, marker ->
            assertStored(session.events.fetchForWriting<SimpleAggregate>(streamId))
            session.store(QuestNote(marker, "should be rolled back"))
            session.saveChanges()
        }
}
