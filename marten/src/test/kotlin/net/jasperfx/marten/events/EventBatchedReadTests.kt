package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.StreamState
import net.jasperfx.events.UnknownEventTypeException
import net.jasperfx.marten.BatchQueryPlan
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QueryPlan
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** A document read in the same batch as events. */
data class BatchedNote(val id: UUID = UUID.randomUUID(), var text: String = "")

/**
 * The event reads of a batch and the stream query plans (#44): `batch.events` (`load`, `fetchStreamState`,
 * `fetchStream` with its bounds), `session.queryByPlan`, `batch.queryByPlan`, `FetchStreamPlan` and
 * `FetchStreamStatePlan`, in the schema `events_batched_reads` (and `events_batched_reads_quick` for the `Quick`
 * leaf).
 *
 * Marten's tests ported here, by their names (Marten 10.7.0, `src/EventSourcingTests`):
 *
 * - `fetching_stream_state.cs`: `can_fetch_the_stream_version_through_batch_query` and
 *   `can_fetch_the_stream_events_through_batch_query`, of both classes (the string twin carries
 *   `_for_a_string_key`).
 * - `fetch_a_single_event_with_metadata.cs`: `fetch_in_batch_query`.
 * - `empty_stream_identity_is_not_a_wildcard.cs`:
 *   `the_batched_fetch_of_the_empty_guid_reads_nothing_when_there_is_no_such_stream` and
 *   `the_batched_fetch_of_an_empty_or_null_key_reads_nothing` (the empty key; a null key is the language's
 *   refusal). The two on `FetchLatest` and `FetchForWriting` are `StreamIdentityGuardCompliance`'s
 *   and `FetchLatestRegressionTests`'.
 * - `fetching_stream_query_plans.cs`: 8 of 8.
 *
 * Each batch of Marten's was measured as one command, with the statements the session's own calls send; here the
 * round trips are counted in [EventBatchedReadRoundTripTests].
 */
abstract class EventBatchedReadTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private val started = QuestStarted(name = "Find the Orb")
    private val joined = MembersJoined(day = 2, location = "Faldor's Farm", members = listOf("Garion", "Polgara", "Belgarath"))
    private val slayed1 = MonsterSlayed(name = "Troll")
    private val slayed2 = MonsterSlayed(name = "Dragon")
    private val joined2 = MembersJoined(day = 5, location = "Sendaria", members = listOf("Silk", "Barak"))

    private fun stringStore(): DocumentStore = storeOptions { options -> options.events { it.streamIdentity(StreamIdentity.AS_STRING) } }

    /** A stream of four events, each from a save of its own, so that each has a time of its own. */
    private fun streamOfFour(): UUID {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(streamId, AEvent())
            session.saveChanges()
            for (event in listOf(BEvent(), CEvent(), DEvent())) {
                Thread.sleep(3)
                session.events.append(streamId, event)
                session.saveChanges()
            }
        }
        return streamId
    }

    private fun versions(events: List<EventEnvelope<*>>): List<Long> = events.map { it.version() }

    // =========== Marten: fetching_stream_state.cs

    @Test
    fun can_fetch_the_stream_version_through_batch_query() {
        val theStreamId = session.events.startNewStream(Quest::class.java, joined, joined2).id()
        session.saveChanges()

        val batch = session.createBatchQuery()

        val stateTask = batch.events.fetchStreamState(theStreamId)

        batch.execute()

        val state = stateTask.get()!!

        assertEquals(theStreamId, state.id())
        assertEquals(2, state.version())
        assertEquals(Quest::class.java, state.aggregateType())
        assertTrue(state.lastTimestamp().isAfter(Instant.EPOCH))
    }

    @Test
    fun can_fetch_the_stream_events_through_batch_query() {
        val theStreamId = session.events.startNewStream(Quest::class.java, joined, joined2).id()
        session.saveChanges()

        val batch = session.createBatchQuery()

        val eventsTask = batch.events.fetchStream(theStreamId)

        batch.execute()

        assertEquals(2, eventsTask.get().size)
    }

    @Test
    fun can_fetch_the_stream_version_through_batch_query_for_a_string_key() {
        stringStore()
        val theStreamKey = "key-" + UUID.randomUUID()
        session.events.startStream(Quest::class.java, theStreamKey, joined, joined2)
        session.saveChanges()

        val batch = session.createBatchQuery()

        val stateTask = batch.events.fetchStreamState(theStreamKey)

        batch.execute()

        val state = stateTask.get()!!

        assertEquals(theStreamKey, state.key())
        assertNull(state.id())
        assertEquals(2, state.version())
        assertEquals(Quest::class.java, state.aggregateType())
        assertTrue(state.lastTimestamp().isAfter(Instant.EPOCH))
    }

    @Test
    fun can_fetch_the_stream_events_through_batch_query_for_a_string_key() {
        stringStore()
        val theStreamKey = "key-" + UUID.randomUUID()
        session.events.startStream(Quest::class.java, theStreamKey, joined, joined2)
        session.saveChanges()

        val batch = session.createBatchQuery()

        val eventsTask = batch.events.fetchStream(theStreamKey)

        batch.execute()

        assertEquals(2, eventsTask.get().size)
        for (event in eventsTask.get()) assertEquals(theStreamKey, event.streamKey())
    }

    // =========== Marten: fetch_a_single_event_with_metadata.cs

    @Test
    fun fetch_in_batch_query() {
        val streamId = session.events.startNewStream(QuestParty::class.java, started, joined, slayed1, slayed2, joined2).id()
        session.saveChanges()

        val events = session.events.fetchStream(streamId)

        val batch = session.createBatchQuery()

        val slayed1_2 = batch.events.load(events[2].id())
        val slayed2_2 = batch.events.load(events[3].id())
        val missing = batch.events.load(UUID.randomUUID())

        batch.execute()

        assertEquals("Troll", assertInstanceOf(MonsterSlayed::class.java, slayed1_2.get()!!.data()).name)
        assertEquals("Dragon", assertInstanceOf(MonsterSlayed::class.java, slayed2_2.get()!!.data()).name)
        assertNull(missing.get())
    }

    // =========== Marten: empty_stream_identity_is_not_a_wildcard.cs

    @Test
    fun the_batched_fetch_of_the_empty_guid_reads_nothing_when_there_is_no_such_stream() {
        session.events.startStream(UUID.randomUUID(), AEvent(), BEvent(), AEvent())
        session.events.startStream(UUID.randomUUID(), AEvent(), CEvent())
        session.saveChanges()

        store.querySession().use { query ->
            val batch = query.createBatchQuery()
            val fetch = batch.events.fetchStream(UUID(0L, 0L))
            batch.execute()

            assertTrue(fetch.get().isEmpty())
        }
    }

    @Test
    fun the_batched_fetch_of_an_empty_or_null_key_reads_nothing() {
        stringStore()
        session.events.startStream("first", AEvent(), BEvent(), AEvent())
        session.events.startStream("second", AEvent(), CEvent())
        session.saveChanges()

        store.querySession().use { query ->
            val batch = query.createBatchQuery()
            val fetch = batch.events.fetchStream("")
            val state = batch.events.fetchStreamState("")
            batch.execute()

            assertTrue(fetch.get().isEmpty())
            // the JVM's own: and it has no state (measured on Marten: null)
            assertNull(state.get())
        }
    }

    // =========== Marten: fetching_stream_query_plans.cs

    @Test
    fun fetch_stream_state_by_query_plan() {
        val streamId = session.events.startNewStream(Quest::class.java, QuestStarted("Destroy the One Ring"), MembersJoined(1, "Hobbiton", listOf("Frodo", "Sam"))).id()
        session.saveChanges()

        val state = session.queryByPlan(FetchStreamStatePlan(streamId))

        assertNotNull(state)
        assertEquals(streamId, state!!.id())
        assertEquals(2, state.version())
    }

    @Test
    fun fetch_stream_state_by_query_plan_with_string_identity() {
        stringStore()
        val key = "one-ring-" + UUID.randomUUID().toString().replace("-", "")
        session.events.append(key, QuestStarted("Destroy the One Ring"), MembersJoined(1, "Hobbiton", listOf("Frodo", "Sam")))
        session.saveChanges()

        val state = session.queryByPlan(FetchStreamStatePlan(key))

        assertNotNull(state)
        assertEquals(key, state!!.key())
        assertEquals(2, state.version())
    }

    @Test
    fun fetch_stream_state_by_query_plan_for_missing_stream_is_null() {
        val state = session.queryByPlan(FetchStreamStatePlan(UUID.randomUUID()))

        assertNull(state)
    }

    @Test
    fun fetch_stream_by_query_plan() {
        val streamId = session.events.startNewStream(
            Quest::class.java, QuestStarted("Destroy the One Ring"), MembersJoined(1, "Hobbiton", listOf("Frodo", "Sam")), MembersJoined(2, "Bree", listOf("Aragorn")),
        ).id()
        session.saveChanges()

        val events = session.queryByPlan(FetchStreamPlan(streamId))

        assertEquals(3, events.size)
        assertInstanceOf(QuestStarted::class.java, events[0].data())
    }

    @Test
    fun fetch_stream_by_query_plan_with_string_identity() {
        stringStore()
        val key = "one-ring-" + UUID.randomUUID().toString().replace("-", "")
        session.events.append(key, QuestStarted("Destroy the One Ring"), MembersJoined(1, "Hobbiton", listOf("Frodo", "Sam")))
        session.saveChanges()

        val events = session.queryByPlan(FetchStreamPlan(key))

        assertEquals(2, events.size)
    }

    @Test
    fun fetch_stream_by_query_plan_with_version_cap() {
        val streamId = session.events.startNewStream(
            Quest::class.java, QuestStarted("Destroy the One Ring"), MembersJoined(1, "Hobbiton", listOf("Frodo", "Sam")), MembersJoined(2, "Bree", listOf("Aragorn")),
        ).id()
        session.saveChanges()

        val events = session.queryByPlan(FetchStreamPlan(streamId, version = 2))

        assertEquals(2, events.size)
        assertEquals(2, events.last().version())
    }

    @Test
    fun fetch_stream_by_query_plan_for_missing_stream_is_empty() {
        val events = session.queryByPlan(FetchStreamPlan(UUID.randomUUID()))

        assertTrue(events.isEmpty())
    }

    @Test
    fun use_both_plans_in_one_batch() {
        val streamId = session.events.startNewStream(Quest::class.java, QuestStarted("Destroy the One Ring"), MembersJoined(1, "Hobbiton", listOf("Frodo", "Sam"))).id()
        session.saveChanges()

        // Start a batch query
        val batch = session.createBatchQuery()

        // Fetching the stream state and the raw events of the same stream in one database round trip
        val stateFetcher = batch.queryByPlan(FetchStreamStatePlan(streamId))
        val eventsFetcher = batch.queryByPlan(FetchStreamPlan(streamId))

        // Execute the batch query
        batch.execute()

        val state = stateFetcher.get()
        val events = eventsFetcher.get()

        assertNotNull(state)
        assertEquals(2, state!!.version())
        assertEquals(2, events.size)
    }

    // =========== the JVM's own: a batched read is the session's read

    /** Every bound in a batch gives what the session's own call gives: the batched statement carries each bound. */
    @Test
    fun a_batched_stream_read_within_bounds_is_the_sessions_read() {
        val streamId = streamOfFour()
        val all = session.events.fetchStream(streamId)
        val third = all[2].timestamp()

        class Bound(val version: Long, val timestamp: Instant?, val fromVersion: Long)
        val bounds = listOf(
            Bound(0, null, 0), Bound(2, null, 0), Bound(0, null, 3), Bound(3, null, 2), Bound(2, null, 3), Bound(9, null, 0), Bound(0, null, 9),
            Bound(-1, null, 0), Bound(0, null, -1), Bound(0, third, 0), Bound(0, third.minusNanos(1_000), 0), Bound(4, third, 2),
            Bound(0, Instant.MIN, 0), Bound(0, Instant.MAX, 0),
        )

        val batch = session.createBatchQuery()
        val results = bounds.map { batch.events.fetchStream(streamId, it.version, it.timestamp, it.fromVersion) }
        val upTo = batch.events.fetchStream(streamId, 3)
        batch.execute()

        for ((i, bound) in bounds.withIndex()) {
            val alone = session.events.fetchStream(streamId, bound.version, bound.timestamp, bound.fromVersion)
            assertEquals(versions(alone), versions(results[i].get()), "version " + bound.version + ", from " + bound.fromVersion + ", at " + bound.timestamp)
        }
        assertEquals(listOf(1L, 2L), versions(results[1].get()))
        assertEquals(listOf(1L, 2L, 3L), versions(results[9].get()))
        assertEquals(listOf(1L, 2L, 3L), versions(upTo.get()))
    }

    @Test
    fun a_batched_stream_read_within_bounds_for_a_string_key() {
        stringStore()
        val key = "key-" + UUID.randomUUID()
        session.events.startStream(key, AEvent(), BEvent(), CEvent(), DEvent())
        session.saveChanges()

        val batch = session.createBatchQuery()
        val whole = batch.events.fetchStream(key)
        val upTo = batch.events.fetchStream(key, 2)
        val window = batch.events.fetchStream(key, 3, null, 2)
        val state = batch.events.fetchStreamState(key)
        batch.execute()

        assertEquals(listOf(1L, 2L, 3L, 4L), versions(whole.get()))
        assertEquals(listOf(1L, 2L), versions(upTo.get()))
        assertEquals(listOf(2L, 3L), versions(window.get()))
        assertEquals(4, state.get()!!.version())
    }

    /** A batched read gives the same event, column for column, as the session's read. */
    @Test
    fun a_batched_event_is_the_row_the_session_reads() {
        storeOptions { options -> options.events { it.enableAllMetadata() } }
        session.correlationId = "correlation"
        session.causationId = "causation"
        session.lastModifiedBy = "somebody"
        session.setHeader("origin", "a test")
        val streamId = session.events.startNewStream(Quest::class.java, started, slayed1).id()
        session.saveChanges()
        val fetched = session.events.fetchStream(streamId)

        val batch = session.createBatchQuery()
        val stream = batch.events.fetchStream(streamId)
        val loads = fetched.map { batch.events.load(it.id()) }
        val state = batch.events.fetchStreamState(streamId)
        batch.execute()

        for ((i, expected) in fetched.withIndex()) {
            for (read in listOf(stream.get()[i], loads[i].get()!!)) {
                assertEquals(expected.id(), read.id())
                assertEquals(expected.version(), read.version())
                assertEquals(expected.sequence(), read.sequence())
                assertEquals(expected.streamId(), read.streamId())
                assertEquals(expected.timestamp(), read.timestamp())
                assertEquals(expected.tenantId(), read.tenantId())
                assertEquals(expected.eventTypeName(), read.eventTypeName())
                assertEquals("correlation", read.correlationId())
                assertEquals("causation", read.causationId())
                assertEquals("somebody", read.userName())
                assertEquals(expected.headers(), read.headers())
                assertEquals(expected.data()!!.javaClass, read.data()!!.javaClass)
            }
        }
        val alone = session.events.fetchStreamState(streamId)!!
        assertEquals(alone, state.get())
    }

    /** Events and a document in one batch, on every kind of session. */
    @Test
    fun events_and_documents_are_read_in_one_batch_on_every_kind_of_session() {
        val note = BatchedNote(text = "beside the events")
        val streamId = session.events.startNewStream(Quest::class.java, started, slayed1).id()
        session.store(note)
        session.saveChanges()

        for (opened in listOf(store.querySession(), store.lightweightSession(), store.identitySession())) {
            opened.use { query ->
                val batch = query.createBatchQuery()
                val state = batch.events.fetchStreamState(streamId)
                val loaded = batch.load(BatchedNote::class.java, note.id)
                val events = batch.events.fetchStream(streamId)
                assertFalse(state.isReady)
                batch.execute()

                assertEquals(2, state.get()!!.version())
                assertEquals("beside the events", loaded.get()!!.text)
                assertEquals(listOf(1L, 2L), versions(events.get()))
                assertEquals(1, query.requestCount)
            }
        }
    }

    /** What the session has queued and not saved is not read, and stays queued (measured on Marten). */
    @Test
    fun a_batch_does_not_read_or_save_the_sessions_pending_events() {
        val streamId = session.events.startNewStream(Quest::class.java, started).id()
        session.saveChanges()
        session.events.append(streamId, slayed1)

        val batch = session.createBatchQuery()
        val state = batch.events.fetchStreamState(streamId)
        val events = batch.events.fetchStream(streamId)
        batch.execute()

        assertEquals(1, state.get()!!.version())
        assertEquals(1, events.get().size)
        assertEquals(1, session.pendingChanges.streams().size)
    }

    /** As the session's reads (measured on Marten in a batch): the state says archived, the stream is empty, the id finds its row. */
    @Test
    fun an_archived_stream_in_a_batch_has_a_state_no_events_and_its_events_by_id() {
        val streamId = session.events.startNewStream(Quest::class.java, started, slayed1).id()
        session.saveChanges()
        val eventId = session.events.fetchStream(streamId)[0].id()
        assertEquals(1, rows.update("mt_streams", "is_archived = TRUE", "where id = ?", streamId))
        assertEquals(2, rows.update("mt_events", "is_archived = TRUE", "where stream_id = ?", streamId))

        val batch = session.createBatchQuery()
        val state = batch.events.fetchStreamState(streamId)
        val events = batch.events.fetchStream(streamId)
        val loaded = batch.events.load(eventId)
        batch.execute()

        assertTrue(state.get()!!.isArchived())
        assertEquals(2, state.get()!!.version())
        assertTrue(events.get().isEmpty())
        assertTrue(loaded.get()!!.isArchived)
    }

    /** A row nobody can make an event of fails the batch at its execute, as it fails the session's read. */
    @Test
    fun an_event_of_a_type_nobody_knows_fails_the_batch_that_reads_it() {
        val streamId = session.events.startNewStream(Quest::class.java, started, slayed1).id()
        session.saveChanges()
        val second = session.events.fetchStream(streamId)[1]
        assertEquals(1, rows.update("mt_events", "mt_dotnet_type = null, type = ?", "where id = ?", "written_elsewhere", second.id()))

        val batch = session.createBatchQuery()
        val state = batch.events.fetchStreamState(streamId)
        batch.events.fetchStream(streamId)
        val failure = assertThrows(UnknownEventTypeException::class.java) { batch.execute() }
        assertTrue(failure.message!!.contains("written_elsewhere"), failure.message)
        assertFalse(state.isReady)

        // a bound that leaves the row out reads the rest, in a batch as alone
        val bounded = session.createBatchQuery()
        val first = bounded.events.fetchStream(streamId, 1)
        bounded.execute()
        assertEquals(listOf(1L), versions(first.get()))
    }

    // =========== the JVM's own: the other identity's id, as the session's calls take it

    /**
     * Marten 10.7.0 has no guard in the batch: the statement goes out and the server refuses the whole batch
     * (42883, `uuid = text`), measured. The JVM refuses the call, as the session's `fetchStream` does on both.
     */
    @Test
    fun a_batched_stream_read_with_the_other_identitys_id_is_refused_at_the_call() {
        val guid = session.createBatchQuery()
        val refused = assertThrows(IllegalStateException::class.java) { guid.events.fetchStream("a-key") }
        assertTrue(refused.message!!.contains("AS_GUID"), refused.message)
        assertThrows(IllegalStateException::class.java) { guid.events.fetchStream("a-key", 2) }
        // the batch is still usable
        val state = guid.events.fetchStreamState(UUID.randomUUID())
        guid.execute()
        assertNull(state.get())

        stringStore()
        val string = session.createBatchQuery()
        val other = assertThrows(IllegalStateException::class.java) { string.events.fetchStream(UUID.randomUUID()) }
        assertTrue(other.message!!.contains("AS_STRING"), other.message)
        assertThrows(IllegalStateException::class.java) { string.events.fetchStream(UUID.randomUUID(), 0, null, 2) }
    }

    /** Marten's two results (measured in a batch too): null for a key on a store of Guid ids, a failure for a Guid on a store of keys. */
    @Test
    fun a_batched_stream_state_with_the_other_identitys_id_has_martens_two_results() {
        val guid = session.createBatchQuery()
        val state = guid.events.fetchStreamState("a-key")
        WireCounter().use { wire ->
            guid.execute()
            assertEquals(0, wire.roundTrips())
        }
        assertNull(state.get())

        stringStore()
        val string = session.createBatchQuery()
        val refused = assertThrows(IllegalStateException::class.java) { string.events.fetchStreamState(UUID.randomUUID()) }
        assertTrue(refused.message!!.contains("AS_STRING"), refused.message)
    }

    // =========== the JVM's own: the batch's own rules hold for its event reads

    @Test
    fun a_batched_event_read_is_not_ready_before_the_batch_runs_and_cannot_join_one_that_ran() {
        val batch = session.createBatchQuery()
        val state = batch.events.fetchStreamState(UUID.randomUUID())
        assertFalse(state.isReady)
        assertThrows(IllegalStateException::class.java) { state.get() }

        batch.execute()
        assertTrue(state.isReady)

        assertThrows(IllegalStateException::class.java) { batch.events.fetchStreamState(UUID.randomUUID()) }
        assertThrows(IllegalStateException::class.java) { batch.events.fetchStream(UUID.randomUUID()) }
        assertThrows(IllegalStateException::class.java) { batch.events.load(UUID.randomUUID()) }
        assertThrows(IllegalStateException::class.java) { batch.queryByPlan(FetchStreamStatePlan(UUID.randomUUID())) }
    }

    @Test
    fun a_closed_session_runs_no_plan_and_no_batch() {
        val closed = store.querySession()
        val batch = closed.createBatchQuery()
        batch.events.fetchStream(UUID.randomUUID())
        closed.close()

        assertThrows(IllegalStateException::class.java) { closed.queryByPlan(FetchStreamPlan(UUID.randomUUID())) }
        assertThrows(IllegalStateException::class.java) { batch.execute() }
    }

    // =========== the JVM's own: plans

    /** A plan is any class of the application's: a lambda in Kotlin and in Java, alone and as a batch item. */
    @Test
    fun an_applications_own_plan_runs_alone_and_in_a_batch() {
        val streamId = session.events.startNewStream(Quest::class.java, started, slayed1, slayed2).id()
        session.saveChanges()

        val monsters = QueryPlan { query -> query.events.fetchStream(streamId).mapNotNull { (it.data() as? MonsterSlayed)?.name } }
        assertEquals(listOf("Troll", "Dragon"), session.queryByPlan(monsters))

        val version = BatchQueryPlan { batch -> batch.events.fetchStreamState(streamId) }
        val batch = session.createBatchQuery()
        val state = batch.queryByPlan(version)
        val events = batch.queryByPlan(FetchStreamPlan(streamId, fromVersion = 2))
        batch.execute()

        assertEquals(3, state.get()!!.version())
        assertEquals(listOf(2L, 3L), versions(events.get()))
    }

    @Test
    fun the_stream_plans_carry_every_bound_alone_and_in_a_batch() {
        val streamId = streamOfFour()
        val third = session.events.fetchStream(streamId)[2].timestamp()

        val plans = listOf(
            FetchStreamPlan(streamId) to listOf(1L, 2L, 3L, 4L),
            FetchStreamPlan(streamId, 2) to listOf(1L, 2L),
            FetchStreamPlan(streamId, 0, third) to listOf(1L, 2L, 3L),
            FetchStreamPlan(streamId, 3, null, 2) to listOf(2L, 3L),
            FetchStreamPlan(streamId, 4, third, 3) to listOf(3L),
        )

        val batch = session.createBatchQuery()
        val batched = plans.map { batch.queryByPlan(it.first) }
        batch.execute()

        for ((i, plan) in plans.withIndex()) {
            assertEquals(plan.second, versions(session.queryByPlan(plan.first)), "alone, plan $i")
            assertEquals(plan.second, versions(batched[i].get()), "batched, plan $i")
        }
    }

    @Test
    fun the_stream_plans_refuse_the_other_identitys_id_as_the_calls_do() {
        assertThrows(IllegalStateException::class.java) { session.queryByPlan(FetchStreamPlan("a-key")) }
        assertNull(session.queryByPlan(FetchStreamStatePlan("a-key")))
        val batch = session.createBatchQuery()
        assertThrows(IllegalStateException::class.java) { batch.queryByPlan(FetchStreamPlan("a-key")) }
    }

    // =========== the JVM's own: a store with no event tables (measured on Marten for a batch, each setting)

    private fun eventTables(): Long = dataSource().connection.use { connection ->
        connection.prepareStatement("select count(*) from information_schema.tables where table_schema = ? and table_name in ('mt_events', 'mt_streams')").use {
            it.setString(1, schemaName)
            it.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    private fun batchOfThree(store: DocumentStore): () -> Unit {
        val query = store.querySession()
        val batch = query.createBatchQuery()
        val state = batch.events.fetchStreamState(UUID.randomUUID())
        val events = batch.events.fetchStream(UUID.randomUUID())
        val loaded = batch.events.load(UUID.randomUUID())
        return {
            query.use {
                batch.execute()
                assertNull(state.get())
                assertTrue(events.get().isEmpty())
                assertNull(loaded.get())
            }
        }
    }

    @Test
    fun a_batch_on_a_store_with_no_event_tables_creates_them_where_the_store_may() {
        for (autoCreate in listOf<AutoCreate>(AutoCreate.CREATE_ONLY, AutoCreate.CREATE_OR_UPDATE, AutoCreate.ALL)) {
            val execute = batchOfThree(storeOptions { it.autoCreate(autoCreate) })
            // enlisting a read creates nothing: the batch's execute is the first use
            assertEquals(0L, eventTables())

            execute()

            assertEquals(2L, eventTables())
        }
    }

    /** Marten: the server's 42P01 as it comes, a `PostgresException`. The JVM: the driver's, the same way. */
    @Test
    fun a_batch_on_a_store_with_no_event_tables_that_may_create_nothing_fails_over_the_missing_table() {
        val execute = batchOfThree(storeOptions { it.autoCreate(AutoCreate.NONE) })

        val failure = assertThrows(SQLException::class.java) { execute() }

        assertEquals("42P01", failure.sqlState)
        assertEquals(0L, eventTables())
    }
}

class EventBatchedReadTests : EventBatchedReadTestsBase("events_batched_reads", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class QuickEventBatchedReadTests : EventBatchedReadTestsBase("events_batched_reads_quick", EventAppendMode.QUICK)

/**
 * What a batch of event reads sends, counted on the wire (#44), over ONE connection, in the schema
 * `events_batched_read_round_trips`: every read of a batch in one round trip, with the documents of the same batch,
 * as Marten 10.7.0 sends one command (measured); a plan alone is its call's one round trip.
 */
class EventBatchedReadRoundTripTests : StoreContext<EventBatchedReadRoundTripsFixture>(EventBatchedReadRoundTripsFixture::class.java) {
    private fun stored(): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use {
            it.events.startStream(Quest::class.java, id, QuestStarted("Away"), MonsterSlayed("Troll"), AEvent())
            it.saveChanges()
        }
    }

    @Test
    fun a_batch_of_every_event_read_and_a_document_is_one_round_trip() {
        val id = stored()
        val note = BatchedNote(text = "one round trip")
        store.lightweightSession().use { it.store(note); it.saveChanges() }

        store.querySession().use { query ->
            val first = query.events.fetchStream(id)[0].id()
            val before = fixture.connection.checkouts()

            WireCounter().use { wire ->
                val batch = query.createBatchQuery()
                val state = batch.events.fetchStreamState(id)
                val whole = batch.events.fetchStream(id)
                val upTo = batch.events.fetchStream(id, 2)
                val bounded = batch.events.fetchStream(id, 3, Instant.now(), 2)
                val event = batch.events.load(first)
                val missing = batch.events.load(UUID.randomUUID())
                val document = batch.load(BatchedNote::class.java, note.id)
                val byPlan = batch.queryByPlan(FetchStreamPlan(id, fromVersion = 3))
                val stateByPlan = batch.queryByPlan(FetchStreamStatePlan(id))
                assertEquals(0, wire.roundTrips(), "enlisting sends nothing")

                batch.execute()

                assertEquals(1, wire.roundTrips(), wire.messages().joinToString("\n"))
                assertEquals(3, state.get()!!.version())
                assertEquals(3, whole.get().size)
                assertEquals(2, upTo.get().size)
                assertEquals(2, bounded.get().size)
                assertNotNull(event.get())
                assertNull(missing.get())
                assertEquals("one round trip", document.get()!!.text)
                assertEquals(1, byPlan.get().size)
                assertEquals(3, stateByPlan.get()!!.version())
            }

            // the batch took the connection once and gave it back
            assertEquals(before + 1, fixture.connection.checkouts())
            assertEquals(2, query.requestCount)
        }
    }

    @Test
    fun a_plan_alone_is_one_round_trip() {
        val id = stored()
        store.querySession().use { query ->
            WireCounter().use { wire ->
                assertEquals(3, query.queryByPlan(FetchStreamStatePlan(id))!!.version())
                assertEquals(1, wire.roundTrips(), wire.messages().joinToString("\n"))
            }
            WireCounter().use { wire ->
                assertEquals(2, query.queryByPlan(FetchStreamPlan(id, 2)).size)
                assertEquals(1, wire.roundTrips(), wire.messages().joinToString("\n"))
            }
        }
    }
}

class EventBatchedReadRoundTripsFixture : StoreFixture("events_batched_read_round_trips") {
    /** The one connection every session of the fixture's store works on. */
    val connection = SingleConnectionDataSource()

    override fun dataSource(): DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.registerDocumentType(BatchedNote::class.java)
        options.events { it.addEventTypes(listOf(QuestStarted::class.java, MonsterSlayed::class.java, AEvent::class.java)) }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
        // the store's first use of the events checks their schema, on a connection of its own
        store.lightweightSession().use { it.events.startStream(UUID.randomUUID(), AEvent()); it.saveChanges() }
    }
}
