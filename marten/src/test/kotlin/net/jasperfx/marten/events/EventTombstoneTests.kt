package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventNamingStyle
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StorageConstants
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.Tombstone
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionHandler
import net.jasperfx.weasel.CallerOwnedTransaction
import net.jasperfx.weasel.DocumentAlreadyExistsException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * The tombstones of a failed save (#43), in the schema `events_tombstones`: Marten 10.7.0's tests by name, each
 * under the file it is from, and the JVM's own for the row a tombstone is.
 *
 * A save fails here in one of two ways the store decides on reading an answer, so the append's answer was read
 * before and the events carry their sequences: Marten's `FailingOperation`, or an insert of a stored id. Where
 * Marten waits for its tombstones (`WaitForPendingTombstonesAsync`) these wait for the store's.
 *
 * Marten runs its theories once per append mode, stream identity and tenancy; here each runs under the default
 * mode and under `Quick` (a leaf class each), for Guid ids and string keys, and the three of the workflow specs
 * under conjoined tenancy too, where the tombstones are the failing session's tenant's (#49). A Marten test that
 * reads a stream's state (`FetchStreamStateAsync`, the reads node's) reads `mt_streams` here.
 */
abstract class EventTombstoneTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun configure(identity: StreamIdentity, tenancy: TenancyStyle = TenancyStyle.SINGLE): DocumentStore =
        storeOptions { options -> options.events { it.streamIdentity(identity).tenancyStyle(tenancy) } }

    /** Marten's specs open a session of one tenant on a conjoined store, and of the default tenant on any other. */
    private fun tenantOf(tenancy: TenancyStyle): String = if (tenancy == TenancyStyle.CONJOINED) "green" else StorageConstants.DEFAULT_TENANT_ID

    private fun newStream(identity: StreamIdentity): Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else UUID.randomUUID().toString()

    private fun appendTo(session: DocumentSession, stream: Any, vararg events: Any) {
        if (stream is UUID) session.events.append(stream, *events) else session.events.append(stream as String, *events)
    }

    /** The id or key of [store]'s tombstone stream. */
    private fun tombstoneStream(store: DocumentStore): Any = if (store.events.isGuid) store.events.tombstoneStreamId else Tombstone.STREAM_KEY

    private fun tombstones(store: DocumentStore, tenant: String = StorageConstants.DEFAULT_TENANT_ID) = store.querySession(tenant).use { session ->
        val stream = tombstoneStream(store)
        if (stream is UUID) session.events.fetchStream(stream) else session.events.fetchStream(stream as String)
    }

    private fun tombstoneCount(): Long = rows.select("count(*)", "mt_events", "where type = ?", "tombstone")[0][0] as Long

    /** Marten's `ReadSequenceStateAsync`: the sequence's last value, the highest stored `seq_id` and how many tombstones there are. */
    private fun sequenceState(store: DocumentStore): Triple<Long, Long, Long> {
        // marten#5688: tombstones are written off the failed save's path
        assertTrue(store.tombstones.awaitPending(), "the tombstone writes ended")
        return Triple(
            rows.select("last_value", "mt_events_sequence")[0][0] as Long,
            rows.select("coalesce(max(seq_id), 0)", "mt_events")[0][0] as Long,
            tombstoneCount(),
        )
    }

    /** A stored document: inserting its id again fails a save after the event statements, on reading the insert's answer. */
    private fun seedNote(store: DocumentStore): QuestNote = QuestNote(text = "stored").also { note ->
        store.lightweightSession().use { it.store(note); it.saveChanges() }
    }

    // =========== Marten: EventSourcingTests/appending_events_workflow_specs.cs

    private fun can_establish_the_tombstone_stream_from_scratch(identity: StreamIdentity, tenancy: TenancyStyle = TenancyStyle.SINGLE) {
        val store = configure(identity, tenancy)
        store.storage.ensureEventStorageExists()

        store.lightweightSession(tenantOf(tenancy)).use { session ->
            session.queueOperation(EstablishTombstoneStream(store.events, tenantOf(tenancy)))
            session.saveChanges()
        }

        // the stream's row, at version 0 and with no type: Marten's FetchStreamStateAsync finds it
        assertEquals(listOf<Any?>(0L, null, tenantOf(tenancy)), rows.streamRow(tombstoneStream(store)))
    }

    @Test fun can_establish_the_tombstone_stream_from_scratch_for_guid_ids() = can_establish_the_tombstone_stream_from_scratch(StreamIdentity.AS_GUID)

    @Test fun can_establish_the_tombstone_stream_from_scratch_for_string_keys() = can_establish_the_tombstone_stream_from_scratch(StreamIdentity.AS_STRING)

    @Test fun can_establish_the_tombstone_stream_from_scratch_for_guid_ids_conjoined() =
        can_establish_the_tombstone_stream_from_scratch(StreamIdentity.AS_GUID, TenancyStyle.CONJOINED)

    @Test fun can_establish_the_tombstone_stream_from_scratch_for_string_keys_conjoined() =
        can_establish_the_tombstone_stream_from_scratch(StreamIdentity.AS_STRING, TenancyStyle.CONJOINED)

    private fun can_re_run_the_tombstone_stream(identity: StreamIdentity, tenancy: TenancyStyle = TenancyStyle.SINGLE) {
        val store = configure(identity, tenancy)
        store.storage.ensureEventStorageExists()

        repeat(2) {
            store.lightweightSession(tenantOf(tenancy)).use { session ->
                session.queueOperation(EstablishTombstoneStream(store.events, tenantOf(tenancy)))
                session.saveChanges()
            }
        }

        assertNotNull(rows.streamRow(tombstoneStream(store)))
        assertEquals(1L, rows.count("mt_streams"))
    }

    @Test fun can_re_run_the_tombstone_stream_for_guid_ids() = can_re_run_the_tombstone_stream(StreamIdentity.AS_GUID)

    @Test fun can_re_run_the_tombstone_stream_for_string_keys() = can_re_run_the_tombstone_stream(StreamIdentity.AS_STRING)

    @Test fun can_re_run_the_tombstone_stream_for_guid_ids_conjoined() =
        can_re_run_the_tombstone_stream(StreamIdentity.AS_GUID, TenancyStyle.CONJOINED)

    @Test fun can_re_run_the_tombstone_stream_for_string_keys_conjoined() =
        can_re_run_the_tombstone_stream(StreamIdentity.AS_STRING, TenancyStyle.CONJOINED)

    private fun exercise_tombstone_workflow_async(identity: StreamIdentity, tenancy: TenancyStyle = TenancyStyle.SINGLE) {
        val store = configure(identity, tenancy)

        store.lightweightSession(tenantOf(tenancy)).use { session ->
            appendTo(session, newStream(identity), AEvent(), BEvent(), CEvent())
            session.queueOperation(FailingOperation())
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
        }

        // marten#5688: tombstones are written off the failed save's path
        assertTrue(store.tombstones.awaitPending())

        assertNotNull(rows.streamRow(tombstoneStream(store)))
        val events = tombstones(store, tenantOf(tenancy))
        assertEquals(3, events.size)
        for (event in events) assertInstanceOf(Tombstone::class.java, event.data())
    }

    @Test fun exercise_tombstone_workflow_async_for_guid_ids() = exercise_tombstone_workflow_async(StreamIdentity.AS_GUID)

    @Test fun exercise_tombstone_workflow_async_for_string_keys() = exercise_tombstone_workflow_async(StreamIdentity.AS_STRING)

    @Test fun exercise_tombstone_workflow_async_for_guid_ids_conjoined() =
        exercise_tombstone_workflow_async(StreamIdentity.AS_GUID, TenancyStyle.CONJOINED)

    @Test fun exercise_tombstone_workflow_async_for_string_keys_conjoined() =
        exercise_tombstone_workflow_async(StreamIdentity.AS_STRING, TenancyStyle.CONJOINED)

    // =========== Marten: EventSourcingTests/Bugs/AppendConcurrency/Bug_5454_start_stream_sequence_gap.cs

    @Test
    fun a_start_stream_whose_batch_fails_afterwards_leaves_no_unfilled_sequence_number() {
        val store = configure(StreamIdentity.AS_GUID)
        // the document whose second insert fails the batch after the event statements have drawn their sequences
        val note = seedNote(store)

        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, UUID.randomUUID(), AEvent(), BEvent())
            session.insert(QuestNote(note.id, "the same id again"))
            assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
        }

        val (lastValue, maxSequence, tombstones) = sequenceState(store)
        // the two numbers the rolled-back start drew are filled by tombstones, so a reader in sequence order sees no gap
        assertEquals(2L, tombstones)
        assertEquals(lastValue, maxSequence)
    }

    @Test
    fun a_start_stream_on_an_id_already_in_use_still_collides_and_draws_no_sequence() {
        val store = configure(StreamIdentity.AS_GUID)
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent())
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, streamId, CEvent())
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }

        // the function checks the version before any nextval(), so the collision advances nothing and needs no tombstone
        val (lastValue, maxSequence, tombstones) = sequenceState(store)
        assertEquals(lastValue, maxSequence)
        assertEquals(0L, tombstones)
        // and the JVM writes no tombstone stream with nothing in it, where Marten 10.7.0 writes its row
        assertNull(rows.streamRow(tombstoneStream(store)))
        assertEquals(1L, rows.count("mt_streams"))
    }

    @Test
    fun a_start_stream_that_succeeds_still_versions_from_one() {
        val store = configure(StreamIdentity.AS_GUID)
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent(), CEvent())
            session.saveChanges()
        }

        assertEquals(listOf<Any?>(3L, "simple_aggregate"), rows.streamRow(streamId)!!.take(2))
        val events = store.querySession().use { it.events.fetchStream(streamId) }
        assertEquals(3, events.size)
        assertEquals(1L, events[0].version())
        assertEquals(3L, events[2].version())
        assertTrue(events[0].sequence() < events[2].sequence())
    }

    // =========== Marten: EventSourcingTests/Bugs/AppendConcurrency/Bug_5454_per_event_route_sequence_gap.cs
    // (the `qwst` row of each theory; the other rows are configurations the JVM does not have)

    @Test
    fun a_fetch_for_writing_on_a_missing_stream_whose_batch_fails_afterwards_leaves_no_unfilled_sequence_number() {
        val store = configure(StreamIdentity.AS_GUID)
        val note = seedNote(store)

        store.lightweightSession().use { session ->
            val stream = session.events.fetchForWriting(SimpleAggregate::class.java, UUID.randomUUID())
            assertNull(stream.aggregate())
            stream.appendMany(AEvent(), BEvent())
            session.insert(QuestNote(note.id, "the same id again"))
            assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
        }

        val (lastValue, maxSequence, tombstones) = sequenceState(store)
        assertEquals(2L to 0L, tombstones to lastValue - maxSequence, "(tombstones written, sequence numbers left unfilled above the highest stored seq_id)")
    }

    // =========== Marten: EventSourcingTests/Bugs/Appending/Bug_2260_tombstone_events_violate_streamid_version_uniqueness.cs

    private fun subsequent_tombstone_events_increment_tombstone_stream_version(identity: StreamIdentity) {
        val store = configure(identity)

        // two failed saves, each with its own tombstones in the one tombstone stream
        repeat(2) {
            store.lightweightSession().use { session ->
                appendTo(session, newStream(identity), AEvent(), BEvent(), CEvent())
                session.queueOperation(FailingOperation())
                assertThrows(ArithmeticException::class.java) { session.saveChanges() }
            }
        }

        val (lastValue, maxSequence, tombstones) = sequenceState(store)
        assertEquals(6L, tombstones, "both batches were written: neither met the other on the stream's (stream_id, version) key")
        assertEquals(lastValue, maxSequence)
        val written = rows.select("seq_id, version", "mt_events", "where type = ? order by seq_id", "tombstone")
        assertEquals((1L..6L).map { listOf<Any?>(it, it) }, written, "a tombstone's version is its sequence")
    }

    @Test fun subsequent_tombstone_events_increment_tombstone_stream_version_for_guid_ids() =
        subsequent_tombstone_events_increment_tombstone_stream_version(StreamIdentity.AS_GUID)

    @Test fun subsequent_tombstone_events_increment_tombstone_stream_version_for_string_keys() =
        subsequent_tombstone_events_increment_tombstone_stream_version(StreamIdentity.AS_STRING)

    // =========== Marten: EventSourcingTests/Bugs/Appending/Bug_2289_tombstone_events_violate_seq_id_uniqueness.cs

    @Test
    fun ensure_tombstone_event_has_sequence_set() {
        val store = configure(StreamIdentity.AS_GUID)
        val joined = MembersJoined(members = listOf("Rand", "Matt", "Perrin", "Thom"))
        val departed = MembersDeparted(members = listOf("Thom"))

        store.lightweightSession().use { session ->
            val stream = session.events.startStream(Quest::class.java, UUID.randomUUID(), joined).id()
            session.saveChanges()

            session.events.appendExpectingVersion(stream, 2, departed)
            store.lightweightSession().use { other ->
                other.events.append(stream, MembersJoined(members = listOf("Egwene")), MembersDeparted(members = listOf("Perrin")))
                other.saveChanges()
            }
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        }

        assertTrue(store.tombstones.awaitPending())
        // Marten reads the first event by sequence (QueryAllRawEvents, the query nodes'): no row is at sequence 0
        assertEquals(1L, rows.select("min(seq_id)", "mt_events")[0][0])
        assertEquals(0L, rows.select("count(*)", "mt_events", "where seq_id = 0")[0][0])
    }

    // =========== Marten: EventSourcingTests/Bugs/EventTypes/Bug_3874_able_to_read_archived_and_tombstone_from_older_names.cs

    @Test
    fun write_then_read_tombstone() {
        val store = configure(StreamIdentity.AS_GUID)
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(streamId, Tombstone())
            session.saveChanges()
        }
        assertEquals(1, rows.update("mt_events", "mt_dotnet_type = ?", "", "Marten.Events.Operations.Tombstone, Marten"))

        // a store that never wrote a tombstone, so it has no mapping for the alias: the stored name is what it reads by
        val reader = storeOptions(false) { options -> options.events { it.streamIdentity(StreamIdentity.AS_GUID) } }
        for (from in listOf(store, reader)) {
            val events = from.querySession().use { it.events.fetchStream(streamId) }
            assertInstanceOf(Tombstone::class.java, events.single().data())
        }
    }

    // =========== Marten: EventSourcingTests/Bugs/Bug_5688_cancelled_save_leaves_transaction_open.cs
    // (the cancellation tests have no counterpart: a JVM save takes no cancellation token)

    @Test
    fun failed_save_on_a_caller_owned_transaction_does_not_wait_on_itself() {
        val store = configure(StreamIdentity.AS_GUID)
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, streamId, AEvent())
            session.saveChanges()
        }
        val note = seedNote(store)
        val pipeline = CommandPipeline.builder(store).build()

        dataSource().connection.use { connection ->
            val transaction = CallerOwnedTransaction(connection)
            // A failure the store finds on reading an answer, with the transaction healthy: the store does not roll a
            // caller's transaction back, so the event's row at its sequence stays uncommitted until the caller ends it
            val handler = SessionHandler<UUID, Unit> { stream, session ->
                session.events.append(stream, BEvent())
                session.insert(QuestNote(note.id, "the same id again"))
            }
            val started = System.nanoTime()
            assertThrows(DocumentAlreadyExistsException::class.java) { pipeline.execute(streamId, handler, transaction) }
            val seconds = (System.nanoTime() - started) / 1_000_000_000.0
            assertTrue(seconds < 2.0, "the failed save did not wait for its own tombstone, which waits for this transaction: $seconds s")
            assertEquals(1, store.tombstones.pending(), "the tombstone write is waiting behind the caller's transaction")
            assertEquals(0L, tombstoneCount())

            // once the caller ends its transaction the sequence number is free and the tombstone lands
            connection.rollback()
        }

        val (lastValue, maxSequence, tombstones) = sequenceState(store)
        assertEquals(1L, tombstones)
        assertEquals(lastValue, maxSequence)
        assertEquals(1L, rows.streamVersion(streamId))
    }

    // =========== the JVM's own

    private fun a_tombstone_is_the_row_marten_writes(identity: StreamIdentity) {
        val store = configure(identity)
        val stream = newStream(identity)
        store.lightweightSession().use { session ->
            appendTo(session, stream, AEvent())
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            appendTo(session, stream, BEvent(), CEvent())
            session.queueOperation(FailingOperation())
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
        }
        assertTrue(store.tombstones.awaitPending())

        // every column of the two rows, as measured on Marten 10.7.0 (interop: EventSliceMartenRowsTests)
        val columns = "seq_id, version, stream_id, data::text, bdata, type, mt_dotnet_type, \"timestamp\"::text, tenant_id, is_archived"
        val written = rows.select(columns, "mt_events", "where type = ? order by seq_id", "tombstone")
        val tombstoneStream = tombstoneStream(store)
        fun row(sequence: Long) = listOf<Any?>(
            sequence, sequence, tombstoneStream, "{}", null, "tombstone", "JasperFx.Events.Tombstone, JasperFx.Events", "-infinity",
            StorageConstants.DEFAULT_TENANT_ID, false,
        )
        assertEquals(listOf(row(2L), row(3L)), written)
        val ids = rows.select("id", "mt_events", "where type = ? order by seq_id", "tombstone").map { it[0] }
        assertEquals(2, ids.toSet().size)
        assertEquals(rows.select("id", "mt_events", "where type = ? order by id", "tombstone").map { it[0] }, ids,
            "sequential ids: PostgreSQL orders them as the sequences are ordered")

        // the tombstone stream: no type, version 0, however many tombstones it holds
        assertEquals(listOf<Any?>(0L, null, StorageConstants.DEFAULT_TENANT_ID), rows.streamRow(tombstoneStream))
        // and the stream the save was for is where it was
        assertEquals(1L, rows.streamVersion(stream))

        // read as .NET reads it: the timestamp nobody set is .NET's first instant
        val read = tombstones(store)
        assertEquals(listOf(2L, 3L), read.map { it.sequence() })
        assertEquals(listOf(2L, 3L), read.map { it.version() })
        for (event in read) {
            assertEquals(Tombstone(), event.data())
            assertEquals("tombstone", event.eventTypeName())
            assertEquals(Instant.parse("0001-01-01T00:00:00Z"), event.timestamp())
        }

        // the next append takes the next sequence: nothing is left unfilled behind it
        store.lightweightSession().use { session ->
            appendTo(session, stream, DEvent())
            session.saveChanges()
        }
        assertEquals(2L, rows.streamVersion(stream))
        assertEquals(listOf<Any?>(4L), rows.select("seq_id", "mt_events", "where version = 2 and type = ?", "d_event").single())
    }

    @Test fun a_tombstone_is_the_row_marten_writes_for_guid_ids() = a_tombstone_is_the_row_marten_writes(StreamIdentity.AS_GUID)

    @Test fun a_tombstone_is_the_row_marten_writes_for_string_keys() = a_tombstone_is_the_row_marten_writes(StreamIdentity.AS_STRING)

    @Test
    fun a_tombstone_carries_no_metadata_whatever_the_session_has() {
        val store = storeOptions { options -> options.events { it.enableAllMetadata() } }
        store.lightweightSession().use { session ->
            session.correlationId = "correlation"
            session.causationId = "causation"
            session.lastModifiedBy = "somebody"
            session.setHeader("color", "blue")
            session.events.append(UUID.randomUUID(), AEvent())
            session.queueOperation(FailingOperation())
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
        }
        assertTrue(store.tombstones.awaitPending())

        val written = rows.select("correlation_id, causation_id, headers, user_name", "mt_events", "where type = ?", "tombstone")
        assertEquals(listOf(listOf<Any?>(null, null, null, null)), written)
    }

    /**
     * Marten names the tombstone's mapping by the store's naming style like any event type (`EventMappingFor<Tombstone>()`),
     * so under the full style the alias is the .NET type's full name (measured on Marten 10.7.0:
     * `EventTombstoneInteropTests`, the shape `event-names-full`).
     */
    @Test
    fun a_tombstone_is_named_by_the_stores_naming_style_and_read_by_a_store_of_another() {
        val full = storeOptions { options -> options.events { it.namingStyle(EventNamingStyle.FULL_TYPE_NAME) } }
        full.lightweightSession().use { session ->
            session.events.append(UUID.randomUUID(), AEvent())
            session.queueOperation(FailingOperation())
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
        }
        assertTrue(full.tombstones.awaitPending())

        val written = rows.select("type, mt_dotnet_type, stream_id", "mt_events", "where seq_id = 1").single()
        assertEquals(listOf<Any?>("JasperFx.Events.Tombstone", "JasperFx.Events.Tombstone, JasperFx.Events"), written.take(2))
        assertInstanceOf(Tombstone::class.java, tombstones(full).single().data())

        // a store on the classic style has no mapping under that alias: it reads the row by its stored .NET name
        val classic = storeOptions(false) { }
        val read = classic.querySession().use { it.events.fetchStream(written[2] as UUID) }
        assertInstanceOf(Tombstone::class.java, read.single().data())
    }

    @Test
    fun the_events_of_a_failed_save_draw_new_sequences_at_the_next_save_and_no_number_is_filled_twice() {
        val store = configure(StreamIdentity.AS_GUID)
        val streamId = UUID.randomUUID()

        store.lightweightSession().use { session ->
            val action = session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent())
            // refused once on reading its answer, then refused by the server, then let through
            session.queueOperation(FailingOperation(times = 1))
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
            assertEquals(listOf(1L, 2L), action.events().map { it.sequence() }, "the events keep the numbers the failed save drew, as in Marten")
            assertTrue(store.tombstones.awaitPending())
            assertEquals(2L, tombstoneCount())

            // the server refuses this save, so no answer of it is read: the numbers it drew are not known, and the
            // ones of the save before are not taken for them
            session.queueSqlCommand("select 1 / 0")
            assertThrows(Exception::class.java) { session.saveChanges() }
            assertEquals(listOf(0L, 0L), action.events().map { it.sequence() })
            assertTrue(store.tombstones.awaitPending())
            assertEquals(2L, tombstoneCount(), "nothing was queued for the save whose numbers nobody knows")

            session.ejectAllPendingChanges()
            session.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), BEvent())
            session.saveChanges()
        }

        assertTrue(store.tombstones.awaitPending())
        assertEquals(2L, rows.streamVersion(streamId))
        // 1 and 2 are tombstones, 3 and 4 are the hole of the save the server refused, 5 and 6 are the events
        assertEquals(listOf(listOf<Any?>(1L, "tombstone"), listOf(2L, "tombstone"), listOf(5L, "a_event"), listOf(6L, "b_event")),
            rows.select("seq_id, type", "mt_events", "order by seq_id"))
    }

    @Test
    fun a_save_that_succeeds_writes_no_tombstone_and_no_tombstone_stream() {
        val store = configure(StreamIdentity.AS_STRING)
        store.lightweightSession().use { session ->
            session.events.startStream("party", AEvent(), BEvent())
            session.saveChanges()
        }

        assertEquals(0, store.tombstones.pending())
        assertEquals(0L, tombstoneCount())
        assertNull(rows.streamRow(Tombstone.STREAM_KEY))
    }

    @Test
    fun two_stores_have_tombstone_streams_of_their_own_under_guid_ids_and_one_under_string_keys() {
        val first = configure(StreamIdentity.AS_GUID)
        val second = storeOptions(false) { options -> options.events { it.streamIdentity(StreamIdentity.AS_GUID) } }
        assertTrue(first.events.tombstoneStreamId != second.events.tombstoneStreamId, "one id per store, as .NET has one per process")

        for (store in listOf(first, second)) {
            store.lightweightSession().use { session ->
                session.events.append(UUID.randomUUID(), AEvent())
                session.queueOperation(FailingOperation())
                assertThrows(ArithmeticException::class.java) { session.saveChanges() }
            }
            assertTrue(store.tombstones.awaitPending())
        }
        assertEquals(setOf<Any?>(first.events.tombstoneStreamId, second.events.tombstoneStreamId),
            rows.select("stream_id", "mt_events", "where type = ?", "tombstone").map { it[0] }.toSet())
        // each reads its own stream; the other's tombstone is an event of a stream it does not know
        assertEquals(1, tombstones(first).size)
        assertEquals(1, tombstones(second).size)
    }
}

/** In the JVM's default append mode, `QuickWithServerTimestamps`. */
class EventTombstoneTests : EventTombstoneTestsBase("events_tombstones", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The same tests under the `Quick` append mode, in `events_tombstones_quick`: the `Quick` rows of Marten's theories. */
class QuickEventTombstoneTests : EventTombstoneTestsBase("events_tombstones_quick", EventAppendMode.QUICK)
