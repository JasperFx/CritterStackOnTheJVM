package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.migrations.DatabaseValidationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

/** What the store's observer is told about a failed save's sequences, with every composite the store sent. */
private class QuickReports : StoreObserver {
    val unfilled = ConcurrentLinkedQueue<Pair<Int, String?>>()
    val tombstoneFailures = ConcurrentLinkedQueue<Pair<Int, Throwable>>()
    val composites = ConcurrentLinkedQueue<String>()
    val replaced = ConcurrentLinkedQueue<Pair<String, String>>()

    override fun executing(sql: String) {
        composites.add(sql)
    }

    override fun eventAppendFunctionReplaced(found: String, expected: String) {
        replaced.add(found to expected)
    }

    override fun eventSequencesUnfilled(events: Int, sqlState: String?) {
        unfilled.add(events to sqlState)
    }

    override fun tombstoneWriteFailed(tombstones: Int, failure: Throwable) {
        tombstoneFailures.add(tombstones to failure)
    }
}

/**
 * The `Quick` append mode (#43), in the schema `events_quick_append`: `events.appendMode(EventAppendMode.QUICK)`,
 * Marten's `Events.AppendMode = EventAppendMode.Quick`.
 *
 * What the mode changes, each as Marten 10.7.0 has it:
 * - `mt_quick_append_events` takes no `timestamps` and stamps each event with `now()`;
 * - a start is the stream's row and one insert per event, each handing its sequence back (Marten's routing in
 *   `QuickEventAppender`); everything else is one call of the function;
 * - so a start keeps the store's clock, or the timestamp the application gave the event, and an append carries the
 *   server's time whatever the application set.
 *
 * Marten's own tests of the mode are here by name, each under the file it is from. The tests Marten runs once per
 * append mode are in the classes they were in, as their `Quick…` leaves ([AppendModeContext]).
 */
class EventQuickAppendTests : OneOffConfigurationsContext("events_quick_append") {
    private val rows = TestRows({ dataSource() }, { schemaName })
    private val reports = QuickReports()

    private fun configure(identity: StreamIdentity = StreamIdentity.AS_GUID, more: (StoreOptions.Builder) -> Unit = {}): DocumentStore =
        storeOptions { options ->
            options.observer(reports)
            options.events { it.streamIdentity(identity).appendMode(EventAppendMode.QUICK) }
            more(options)
        }

    private fun newStream(identity: StreamIdentity): Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else "quick-" + UUID.randomUUID()

    private fun start(session: DocumentSession, stream: Any, vararg events: Any) =
        if (stream is UUID) session.events.startStream(SimpleAggregate::class.java, stream, *events)
        else session.events.startStream(SimpleAggregateAsString::class.java, stream as String, *events)

    private fun append(session: DocumentSession, stream: Any, vararg events: Any) =
        if (stream is UUID) session.events.append(stream, *events) else session.events.append(stream as String, *events)

    private fun lastValue(): Long = rows.select("last_value", "mt_events_sequence")[0][0] as Long

    private fun lastSequence(): Long = rows.select("coalesce(max(seq_id), 0)", "mt_events")[0][0] as Long

    private fun tombstoneCount(): Long = rows.select("count(*)", "mt_events", "where type = ?", "tombstone")[0][0] as Long

    private fun databaseNow(): Instant = (rows.select("clock_timestamp()", "mt_events_sequence")[0][0] as Timestamp).toInstant()

    // ---- the function ----

    private fun the_function_takes_no_timestamps_and_stamps_now(identity: StreamIdentity) {
        val store = configure(identity)
        store.storage.applyAllConfiguredChangesToDatabase()

        val definition = rows.functionDefinition("mt_quick_append_events")
        assertFalse(definition.contains("timestamps"), "no timestamps parameter under Quick")
        assertTrue(definition.contains("now()"), "each event is stamped with now()")
        assertTrue(definition.contains("expected_version bigint"))
        assertTrue(definition.contains("for no key update"), "the default lock on the stream's row")
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test fun the_function_takes_no_timestamps_and_stamps_now_for_guid_ids() = the_function_takes_no_timestamps_and_stamps_now(StreamIdentity.AS_GUID)

    @Test fun the_function_takes_no_timestamps_and_stamps_now_for_string_keys() = the_function_takes_no_timestamps_and_stamps_now(StreamIdentity.AS_STRING)

    // ---- the routing ----

    private fun a_start_is_the_streams_row_and_one_insert_per_event(identity: StreamIdentity) {
        val store = configure(identity)
        val stream = newStream(identity)
        store.storage.ensureEventStorageExists()
        reports.composites.clear()

        val action = store.lightweightSession().use { session ->
            start(session, stream, AEvent(), BEvent(), CEvent()).also { session.saveChanges() }
        }

        val sent = reports.composites.single { it.contains("mt_streams") }
        assertTrue(sent.contains("insert into") && sent.contains("mt_streams (id, type, version, tenant_id) values"), sent)
        assertEquals(3, Regex("returning seq_id").findAll(sent).count(), "one insert per event, each handing its sequence back")
        assertFalse(sent.contains("mt_quick_append_events"), "a start under Quick does not call the function")

        // the events know what the server gave them, as after a call of the function
        assertEquals(listOf(1L, 2L, 3L), action.events().map { it.version() })
        assertEquals(listOf(1L, 2L, 3L), action.events().map { it.sequence() })
        val type = if (identity == StreamIdentity.AS_GUID) "simple_aggregate" else "simple_aggregate_as_string"
        assertEquals(listOf<Any?>(3L, type, "*DEFAULT*"), rows.streamRow(stream))
        assertEquals(
            listOf(listOf<Any?>(1L, 1L, "a_event"), listOf<Any?>(2L, 2L, "b_event"), listOf<Any?>(3L, 3L, "c_event")),
            rows.select("seq_id, version, type", "mt_events", "where stream_id = ? order by seq_id", stream),
        )
    }

    @Test fun a_start_is_the_streams_row_and_one_insert_per_event_for_guid_ids() = a_start_is_the_streams_row_and_one_insert_per_event(StreamIdentity.AS_GUID)

    @Test fun a_start_is_the_streams_row_and_one_insert_per_event_for_string_keys() = a_start_is_the_streams_row_and_one_insert_per_event(StreamIdentity.AS_STRING)

    private fun an_append_is_one_call_of_the_function(identity: StreamIdentity) {
        val store = configure(identity)
        val stream = newStream(identity)
        store.lightweightSession().use { session ->
            start(session, stream, AEvent())
            session.saveChanges()
        }
        reports.composites.clear()

        val action = store.lightweightSession().use { session ->
            append(session, stream, BEvent(), CEvent()).also { session.saveChanges() }
        }

        val sent = reports.composites.single { it.contains("mt_quick_append_events") }
        assertFalse(sent.contains("timestamptz"), "no timestamps are sent under Quick: $sent")
        assertFalse(sent.contains("insert into"), sent)
        assertEquals(listOf(2L, 3L), action.events().map { it.version() })
        assertEquals(listOf(2L, 3L), action.events().map { it.sequence() })
        assertEquals(3L, rows.streamVersion(stream))
    }

    @Test fun an_append_is_one_call_of_the_function_for_guid_ids() = an_append_is_one_call_of_the_function(StreamIdentity.AS_GUID)

    @Test fun an_append_is_one_call_of_the_function_for_string_keys() = an_append_is_one_call_of_the_function(StreamIdentity.AS_STRING)

    @Test
    fun an_append_that_starts_its_stream_goes_through_the_function() {
        // Marten: only an action of the type Start takes the dedicated route; a plain append to a stream that is
        // not stored is an append, and the function inserts the stream's row
        val store = configure()
        val stream = UUID.randomUUID()
        reports.composites.clear()

        store.lightweightSession().use { session ->
            session.events.append(stream, AEvent(), BEvent())
            session.saveChanges()
        }

        assertTrue(reports.composites.any { it.contains("mt_quick_append_events") })
        assertFalse(reports.composites.any { it.contains("returning seq_id") })
        assertEquals(2L, rows.streamVersion(stream))
    }

    @Test
    fun a_start_and_appends_in_one_save_are_one_round_trip_with_the_lock_first() {
        val store = configure()
        val stored = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(stored, AEvent())
            session.saveChanges()
        }
        reports.composites.clear()

        val started = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(started, AEvent(), BEvent())
            session.events.append(stored, CEvent())
            session.saveChanges()
        }

        val sent = reports.composites.single()
        val lock = sent.indexOf("for no key update")
        val streamInsert = sent.indexOf("mt_streams (id, type, version, tenant_id)")
        val function = sent.indexOf("mt_quick_append_events")
        assertTrue(lock in 0 until streamInsert && streamInsert < function, "the lock, the start's statements, then the append: $sent")
        assertEquals(2L, rows.streamVersion(started))
        assertEquals(2L, rows.streamVersion(stored))
    }

    // ---- changing the mode ----

    private fun changing_the_append_mode_replaces_the_function_and_keeps_every_row(identity: StreamIdentity) {
        // Every column of the two tables, whatever they are: the row as PostgreSQL writes it.
        fun events() = rows.select("to_jsonb(e)::text", "mt_events", "e order by seq_id").map { it[0] }
        fun streams() = rows.select("to_jsonb(s)::text", "mt_streams", "s order by id").map { it[0] }
        val replaced = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val told = object : StoreObserver {
            override fun eventAppendFunctionReplaced(found: String, expected: String) {
                replaced += found to expected
            }
        }
        fun store(mode: EventAppendMode) = storeOptions(false) { options ->
            options.observer(told)
            options.events { it.streamIdentity(identity).appendMode(mode) }
        }
        val stream = newStream(identity)

        // the default mode writes two events
        TestSchemas.drop(dataSource(), schemaName)
        val first = store(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)
        // every object of the store, so that the function is the one difference the next store finds
        first.storage.applyAllConfiguredChangesToDatabase()
        first.lightweightSession().use { session ->
            start(session, stream, AEvent(), BEvent())
            session.saveChanges()
        }
        assertTrue(rows.functionDefinition("mt_quick_append_events").contains("timestamps timestamp with time zone[]"))
        val written = events() to streams()

        // a store under Quick finds the other form, reports it, and migrates at its first use: a read
        val quick = store(EventAppendMode.QUICK)
        val drift = assertThrows(DatabaseValidationException::class.java) { quick.storage.assertDatabaseMatchesConfiguration() }
        assertTrue(drift.message.contains("Events.AppendMode = EventAppendMode.Quick (the function found takes a timestamps parameter"), drift.message)
        quick.querySession().use { session ->
            val read = if (stream is UUID) session.events.fetchStream(stream) else session.events.fetchStream(stream as String)
            assertEquals(listOf(1L, 2L), read.map { it.version() })
        }
        assertFalse(rows.functionDefinition("mt_quick_append_events").contains("timestamps"), "the function is the Quick mode's")
        assertEquals(1L, rows.functionCount("mt_quick_append_events"))
        assertEquals(written, events() to streams(), "no column of a row that was there changed")
        assertEquals(1, replaced.size, "the observer is told once: $replaced")
        assertTrue(replaced[0].first.contains("timestamps") && !replaced[0].second.contains("timestamps"), replaced.toString())
        quick.storage.assertDatabaseMatchesConfiguration()
        quick.lightweightSession().use { session ->
            append(session, stream, CEvent())
            session.saveChanges()
        }
        val afterQuick = events() to streams()

        // and back
        val back = store(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)
        val driftBack = assertThrows(DatabaseValidationException::class.java) { back.storage.assertDatabaseMatchesConfiguration() }
        assertTrue(driftBack.message.contains("Events.AppendMode = EventAppendMode.QuickWithServerTimestamps"), driftBack.message)
        back.storage.applyAllConfiguredChangesToDatabase()
        assertTrue(rows.functionDefinition("mt_quick_append_events").contains("timestamps timestamp with time zone[]"))
        assertEquals(1L, rows.functionCount("mt_quick_append_events"))
        assertEquals(afterQuick, events() to streams())
        assertEquals(2, replaced.size)
        back.lightweightSession().use { session ->
            append(session, stream, DEvent())
            session.saveChanges()
            val read = if (stream is UUID) session.events.fetchStream(stream) else session.events.fetchStream(stream as String)
            assertEquals(listOf(1L, 2L, 3L, 4L), read.map { it.version() })
        }
        back.storage.assertDatabaseMatchesConfiguration()
    }

    @Test fun changing_the_append_mode_replaces_the_function_and_keeps_every_row_for_guid_ids() =
        changing_the_append_mode_replaces_the_function_and_keeps_every_row(StreamIdentity.AS_GUID)

    @Test fun changing_the_append_mode_replaces_the_function_and_keeps_every_row_for_string_keys() =
        changing_the_append_mode_replaces_the_function_and_keeps_every_row(StreamIdentity.AS_STRING)

    // ---- timestamps ----

    @Test
    fun a_start_keeps_the_stores_clock_and_an_append_carries_the_servers_time() {
        val clientTime = Instant.parse("2001-02-03T04:05:06.123456Z")
        val store = configure { options -> options.events { it.clock(Clock.fixed(clientTime, ZoneOffset.UTC)) } }
        val stream = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(stream, AEvent(), BEvent())
            session.saveChanges()
        }
        val floor = databaseNow()
        store.lightweightSession().use { session ->
            session.events.append(stream, CEvent(), DEvent())
            session.saveChanges()
        }
        val ceiling = databaseNow()

        val events = store.querySession().use { it.events.fetchStream(stream) }
        assertEquals(listOf(clientTime, clientTime), events.take(2).map { it.timestamp() }, "a start is stamped by the store's clock")
        for (event in events.drop(2)) {
            assertTrue(!event.timestamp().isBefore(floor) && !event.timestamp().isAfter(ceiling),
                "an append is stamped by the server: ${event.timestamp()} between $floor and $ceiling")
        }
        // one call of the function is one transaction: both appended events carry its start
        assertEquals(events[2].timestamp(), events[3].timestamp())
    }

    @Test
    fun a_timestamp_set_on_an_event_is_kept_by_a_start_and_replaced_by_an_append() {
        val store = configure()
        val given = Instant.parse("1999-12-31T23:59:59.654321Z")
        val stream = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(stream, session.events.buildEvent(AEvent()).atTimestamp(given), BEvent())
            session.saveChanges()
        }
        val floor = databaseNow()
        store.lightweightSession().use { session ->
            session.events.append(stream, session.events.buildEvent(CEvent()).atTimestamp(given))
            session.saveChanges()
        }

        val events = store.querySession().use { it.events.fetchStream(stream) }
        assertEquals(given, events[0].timestamp(), "the start's event keeps the timestamp it was given")
        assertTrue(events[1].timestamp().isAfter(given), "and its neighbour the clock's")
        assertFalse(events[2].timestamp().isBefore(floor), "an append's timestamp is the server's whatever the event held: ${events[2].timestamp()}")
    }

    // ---- metadata ----

    // Marten: quick_append_end_to_end.append_with_metadata_using_function
    @Test
    fun append_with_metadata_using_function() {
        val store = configure { options -> options.events { it.enableAllMetadata() } }
        val stream = UUID.randomUUID()

        store.lightweightSession().use { session ->
            session.correlationId = "lotr"
            session.causationId = "council"
            session.lastModifiedBy = "elrond"
            session.setHeader("color", "blue")
            // the start takes the dedicated route, the append the function: both carry the session's metadata
            session.events.startStream(stream, AEvent(), BEvent())
            session.saveChanges()
            session.events.append(stream, CEvent())
            session.saveChanges()
        }

        val stored = rows.select("correlation_id, causation_id, user_name, headers ->> 'color'", "mt_events", "where stream_id = ? order by version", stream)
        assertEquals(List(3) { listOf<Any?>("lotr", "council", "elrond", "blue") }, stored)
        val events = store.querySession().use { it.events.fetchStream(stream) }
        assertEquals(listOf("lotr", "lotr", "lotr"), events.map { it.correlationId() })
        assertEquals(listOf("blue", "blue", "blue"), events.map { it.header("color") })
    }

    // Marten: quick_append_end_to_end.an_event_without_headers_stores_sql_null_rather_than_json_null (the Quick row)
    @Test
    fun an_event_without_headers_stores_sql_null_rather_than_json_null() {
        val store = configure { options -> options.events { it.headersEnabled(true) } }
        val stream = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(stream, AEvent())
            session.saveChanges()
            session.events.append(stream, BEvent())
            session.saveChanges()
        }

        // a start's insert and the function alike: SQL NULL, never the JSON null
        assertEquals(listOf(listOf<Any?>(true), listOf<Any?>(true)), rows.select("headers is null", "mt_events", "where stream_id = ? order by version", stream))
    }

    // ---- a start that fails ----

    // Marten: Bug_5454_start_stream_sequence_gap.a_start_stream_on_an_id_already_in_use_still_collides_and_draws_no_sequence (the Quick row)
    private fun a_start_stream_on_an_id_already_in_use_still_collides_and_draws_no_sequence(identity: StreamIdentity) {
        val store = configure(identity)
        val stream = newStream(identity)
        store.lightweightSession().use { session ->
            start(session, stream, AEvent(), BEvent())
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            val action = start(session, stream, CEvent())
            val ex = assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
            assertEquals(stream, ex.id())
            assertEquals(listOf(0L), action.events().map { it.sequence() })
        }

        // the stream's row is refused by its key before any event of the start is inserted
        assertTrue(store.tombstones.awaitPending())
        assertEquals(2L, lastValue())
        assertEquals(2L, lastSequence())
        assertEquals(0L, tombstoneCount())
        assertEquals(1L, rows.count("mt_streams"), "no tombstone stream with nothing under it")
        assertTrue(reports.unfilled.isEmpty(), "nothing was drawn, so nothing is told: ${reports.unfilled}")
    }

    @Test fun a_start_stream_on_an_id_already_in_use_still_collides_and_draws_no_sequence_for_guid_ids() =
        a_start_stream_on_an_id_already_in_use_still_collides_and_draws_no_sequence(StreamIdentity.AS_GUID)

    @Test fun a_start_stream_on_an_id_already_in_use_still_collides_and_draws_no_sequence_for_string_keys() =
        a_start_stream_on_an_id_already_in_use_still_collides_and_draws_no_sequence(StreamIdentity.AS_STRING)

    // Marten: Bug_5454_per_event_route_sequence_gap.a_start_stream_whose_batch_fails_afterwards_leaves_no_unfilled_sequence_number (the `quick` row)
    @Test
    fun a_start_stream_whose_batch_fails_afterwards_leaves_no_unfilled_sequence_number() {
        val store = configure()
        val note = QuestNote(text = "stored")
        store.lightweightSession().use { session ->
            session.insert(note)
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            val action = session.events.startStream(SimpleAggregate::class.java, UUID.randomUUID(), AEvent(), BEvent())
            // decided by the store on reading the insert's answer, so the answers of the start were read before it
            session.insert(QuestNote(note.id, "the same id again"))
            assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
            assertEquals(listOf(1L, 2L), action.events().map { it.sequence() }, "each insert handed its sequence back")
        }

        assertTrue(store.tombstones.awaitPending())
        assertEquals(2L, tombstoneCount(), "the two numbers the rolled-back start drew are filled")
        assertEquals(lastValue(), lastSequence())
        assertTrue(reports.unfilled.isEmpty())
        assertEquals(0L, rows.count("mt_streams") - 1, "only the tombstone stream: the start was rolled back")
    }

    // Marten: Bug_5454_per_event_route_sequence_gap.a_fetch_for_writing_on_a_missing_stream_whose_batch_fails_afterwards_leaves_no_unfilled_sequence_number (the `quick` row)
    @Test
    fun a_fetch_for_writing_on_a_missing_stream_whose_batch_fails_afterwards_leaves_no_unfilled_sequence_number() {
        val store = configure()
        val note = QuestNote(text = "stored")
        store.lightweightSession().use { session ->
            session.insert(note)
            session.saveChanges()
        }

        store.lightweightSession().use { session ->
            val stream = session.events.fetchForWriting(SimpleAggregate::class.java, UUID.randomUUID())
            assertNull(stream.aggregate())
            stream.appendMany(AEvent(), BEvent())
            session.insert(QuestNote(note.id, "the same id again"))
            assertThrows(DocumentAlreadyExistsException::class.java) { session.saveChanges() }
        }

        assertTrue(store.tombstones.awaitPending())
        assertEquals(2L to 0L, tombstoneCount() to lastValue() - lastSequence(), "(tombstones written, sequence numbers left unfilled)")
    }

    @Test
    fun a_refusal_by_the_server_behind_a_start_leaves_its_sequences_unfilled_and_tells_the_observer() {
        // Where the JVM differs from Marten 10.7.0, as under the default mode: the server refuses a statement behind
        // the start in the same round trip, the driver hands over no answer of that round trip, and the store
        // writes no tombstone for a number it never read. Marten reads each answer as it arrives and fills them.
        val store = configure()
        store.lightweightSession().use { session ->
            session.events.startStream(UUID.randomUUID(), AEvent(), BEvent())
            session.saveChanges()
        }

        val refused = UUID.randomUUID()
        store.lightweightSession().use { session ->
            val action = session.events.startStream(refused, AEvent(), BEvent())
            session.queueSqlCommand("select 1 / 0")
            assertThrows(CommandException::class.java) { session.saveChanges() }
            assertEquals(listOf(0L, 0L), action.events().map { it.sequence() }, "no answer of the round trip reached the session")
        }

        assertTrue(store.tombstones.awaitPending())
        assertEquals(listOf(2 to "22012"), reports.unfilled.toList())
        assertEquals(4L, lastValue(), "the two inserts drew their sequences")
        assertEquals(2L, lastSequence(), "and no row holds them")
        assertEquals(0L, tombstoneCount())
        assertNull(rows.streamRow(refused), "the start was rolled back")
    }

    @Test
    fun a_collision_behind_another_start_leaves_the_earlier_starts_sequences_unfilled() {
        val store = configure()
        val stored = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(stored, AEvent(), BEvent())
            session.saveChanges()
        }

        val fresh = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(fresh, AEvent(), BEvent())
            session.events.startStream(stored, CEvent())
            val ex = assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
            assertEquals(stored, ex.id(), "the collision names the stream that is stored")
        }

        assertTrue(store.tombstones.awaitPending())
        // the stream that is stored was refused by the streams' key before it drew anything; the start ahead of it
        // had drawn two
        assertEquals(listOf(2 to "23505"), reports.unfilled.toList())
        assertEquals(4L, lastValue())
        assertEquals(2L, lastSequence())
        assertNull(rows.streamRow(fresh))
    }

    @Test
    fun the_events_of_a_failed_start_draw_new_sequences_at_the_next_save() {
        val store = configure()
        store.lightweightSession().use { session ->
            val stream = UUID.randomUUID()
            val action = session.events.startStream(stream, AEvent(), BEvent())
            session.queueOperation(FailingOperation(times = 1))
            assertThrows(Exception::class.java) { session.saveChanges() }
            assertEquals(listOf(1L, 2L), action.events().map { it.sequence() })

            session.saveChanges()
            assertEquals(listOf(3L, 4L), action.events().map { it.sequence() }, "the same start, with the numbers its inserts drew this time")
            assertEquals(2L, rows.streamVersion(stream))
        }

        assertTrue(store.tombstones.awaitPending())
        assertEquals(2L, tombstoneCount())
        assertEquals(listOf(1L, 2L, 3L, 4L), rows.select("seq_id", "mt_events", "order by seq_id").map { it[0] })
    }
}

/** A data source whose sessions are in the time zone `Europe/Berlin`, on connections of their own. */
private class BerlinSessions(private val source: DataSource) : DataSource by source {
    override fun getConnection(): Connection = source.connection.also { connection ->
        connection.createStatement().use { it.execute("set time zone 'Europe/Berlin'") }
    }
}

/**
 * The `Quick` mode on a session that is not in UTC (#43), in the schema `events_quick_append_time_zone`: Marten
 * 10.7.0's `Bug_6418_quick_append_timestamp_on_non_utc_session`. The function stamps with a bare `now()`, a
 * `timestamptz`, where it once went through a wall-clock value the session's time zone moved by an hour or two.
 */
class EventQuickAppendTimeZoneTests : OneOffConfigurationsContext("events_quick_append_time_zone") {
    // every connection is opened for this class alone, so the setting reaches no other test
    private val berlin = BerlinSessions(TestDataSource())
    private val rows = TestRows({ berlin }, { schemaName })

    override fun dataSource(): DataSource = berlin

    private fun databaseNow(): Instant = (rows.select("clock_timestamp()", "mt_events_sequence")[0][0] as Timestamp).toInstant()

    // Marten: Bug_6418_quick_append_timestamp_on_non_utc_session.quick_append_stamps_the_actual_instant
    private fun quick_append_stamps_the_actual_instant(identity: StreamIdentity) {
        val store = storeOptions { options -> options.events { it.streamIdentity(identity).appendMode(EventAppendMode.QUICK) } }
        store.storage.ensureEventStorageExists()
        assertEquals("Europe/Berlin", rows.select("current_setting('TimeZone')", "mt_events_sequence")[0][0])
        val stream: Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else "bug6418-" + UUID.randomUUID()

        val floor = databaseNow()
        store.lightweightSession().use { session ->
            if (stream is UUID) session.events.startStream(stream, AEvent(), BEvent()) else session.events.startStream(stream as String, AEvent(), BEvent())
            session.saveChanges()
        }
        val afterStart = databaseNow()
        store.lightweightSession().use { session ->
            if (stream is UUID) session.events.append(stream, CEvent(), DEvent()) else session.events.append(stream as String, CEvent(), DEvent())
            session.saveChanges()
        }
        val ceiling = databaseNow()

        val events = store.querySession().use { session ->
            if (stream is UUID) session.events.fetchStream(stream) else session.events.fetchStream(stream as String)
        }
        assertEquals(4, events.size)
        // the append goes through the function, stamped by the database's own clock
        for (event in events.drop(2)) {
            assertTrue(!event.timestamp().isBefore(afterStart) && !event.timestamp().isAfter(ceiling), "event version ${event.version()}: ${event.timestamp()}")
        }
        // the start is stamped by this process's clock, which is not the database's: within a minute of it, where
        // the bug was an hour or two
        for (event in events.take(2)) {
            assertTrue(event.timestamp().isAfter(floor.minusSeconds(60)) && event.timestamp().isBefore(ceiling.plusSeconds(60)),
                "event version ${event.version()}: ${event.timestamp()}")
        }
    }

    @Test fun quick_append_stamps_the_actual_instant_for_string_keys() = quick_append_stamps_the_actual_instant(StreamIdentity.AS_STRING)

    @Test fun quick_append_stamps_the_actual_instant_for_guid_ids() = quick_append_stamps_the_actual_instant(StreamIdentity.AS_GUID)
}

/**
 * `events.useExclusiveLockOnConcurrentAppends(true)` (#43), in the schema `events_exclusive_lock_option`: Marten's
 * `Events.UseExclusiveLockOnConcurrentAppends`. The append function and the statement that locks the rows of a
 * save with several streams take `for update` where the default is `for no key update`. The tests of many writers
 * under the option are the `…ExclusiveLock…` leaves of the concurrency classes.
 */
class EventExclusiveLockOptionTests : OneOffConfigurationsContext("events_exclusive_lock_option") {
    private val rows = TestRows({ dataSource() }, { schemaName })
    private val reports = QuickReports()

    private fun configure(mode: EventAppendMode, exclusive: Boolean): DocumentStore = storeOptions { options ->
        options.observer(reports)
        options.events { it.appendMode(mode).useExclusiveLockOnConcurrentAppends(exclusive) }
    }

    private fun the_function_and_the_lock_statement_take_the_lock_of_the_setting(mode: EventAppendMode, exclusive: Boolean) {
        val store = configure(mode, exclusive)
        store.storage.applyAllConfiguredChangesToDatabase()
        assertEquals(exclusive, store.options.events.useExclusiveLockOnConcurrentAppends)
        val one = UUID.randomUUID()
        val two = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(one, AEvent())
            session.events.startStream(two, AEvent())
            session.saveChanges()
        }

        val definition = rows.functionDefinition("mt_quick_append_events")
        assertEquals(!exclusive, definition.contains("for no key update"), definition)
        assertEquals(exclusive, Regex("for update").containsMatchIn(definition), definition)

        reports.composites.clear()
        store.lightweightSession().use { session ->
            session.events.append(one, BEvent())
            session.events.append(two, BEvent())
            session.saveChanges()
        }
        val sent = reports.composites.single()
        val lock = sent.substringBefore("mt_quick_append_events")
        assertTrue(lock.contains(if (exclusive) "order by id for update" else "order by id for no key update"), "the lock statement: $lock")
        assertEquals(listOf<Long?>(2L, 2L), listOf(rows.streamVersion(one), rows.streamVersion(two)))
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @Test fun the_default_lock_under_the_default_mode() =
        the_function_and_the_lock_statement_take_the_lock_of_the_setting(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, false)

    @Test fun the_exclusive_lock_under_the_default_mode() =
        the_function_and_the_lock_statement_take_the_lock_of_the_setting(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, true)

    @Test fun the_default_lock_under_quick() = the_function_and_the_lock_statement_take_the_lock_of_the_setting(EventAppendMode.QUICK, false)

    @Test fun the_exclusive_lock_under_quick() = the_function_and_the_lock_statement_take_the_lock_of_the_setting(EventAppendMode.QUICK, true)

    /**
     * What the setting changes for an application: `for update` conflicts with the key-share lock an insert into a
     * table that references the stream's row takes, and `for no key update` does not.
     */
    private fun an_append_behind_a_key_share_lock_on_the_streams_row(mode: EventAppendMode, exclusive: Boolean) {
        val store = configure(mode, exclusive)
        val stream = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(stream, AEvent())
            session.saveChanges()
        }

        rows.whileHolding("for key share", "mt_streams", "where id = ?", stream) {
            store.lightweightSession(SessionOptions.builder().timeout(Duration.ofSeconds(1)).build()).use { session ->
                session.events.append(stream, BEvent())
                if (exclusive) assertThrows(CommandException::class.java) { session.saveChanges() } else session.saveChanges()
            }
        }
        assertEquals(if (exclusive) 1L else 2L, rows.streamVersion(stream))
    }

    @Test fun an_append_does_not_wait_for_a_key_share_lock_under_the_default_lock() =
        an_append_behind_a_key_share_lock_on_the_streams_row(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, false)

    @Test fun an_append_waits_for_a_key_share_lock_under_the_exclusive_lock() =
        an_append_behind_a_key_share_lock_on_the_streams_row(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, true)

    @Test fun a_quick_append_does_not_wait_for_a_key_share_lock_under_the_default_lock() =
        an_append_behind_a_key_share_lock_on_the_streams_row(EventAppendMode.QUICK, false)

    @Test fun a_quick_append_waits_for_a_key_share_lock_under_the_exclusive_lock() =
        an_append_behind_a_key_share_lock_on_the_streams_row(EventAppendMode.QUICK, true)

    @Test
    fun turning_the_setting_on_and_off_is_migrated() {
        // the lock is in the function's body and not in its parameters: weasel's diff reads the body
        val stream = UUID.randomUUID()
        val first = configure(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, false)
        first.storage.applyAllConfiguredChangesToDatabase()
        first.lightweightSession().use { session ->
            session.events.startStream(stream, AEvent())
            session.saveChanges()
        }

        val locking = storeOptions(false) { options ->
            options.observer(reports)
            options.events { it.useExclusiveLockOnConcurrentAppends(true) }
        }
        val drift = assertThrows(DatabaseValidationException::class.java) { locking.storage.assertDatabaseMatchesConfiguration() }
        assertTrue(drift.message.contains("mt_quick_append_events"), drift.message)
        locking.lightweightSession().use { session ->
            session.events.append(stream, BEvent())
            session.saveChanges()
        }
        assertFalse(rows.functionDefinition("mt_quick_append_events").contains("for no key update"))
        locking.storage.assertDatabaseMatchesConfiguration()
        // the observer hears of a function found in another form, which is its parameters: these are the store's own
        assertEquals(emptyList<Pair<String, String>>(), reports.replaced.toList())

        val back = storeOptions(false) { }
        back.lightweightSession().use { session ->
            session.events.append(stream, CEvent())
            session.saveChanges()
        }
        assertTrue(rows.functionDefinition("mt_quick_append_events").contains("for no key update"))
        back.storage.assertDatabaseMatchesConfiguration()
        assertEquals(3L, rows.streamVersion(stream))
        assertEquals(1L, rows.functionCount("mt_quick_append_events"))
    }

    @Test
    fun the_append_mode_and_the_lock_are_on_the_options_and_rich_is_refused() {
        val store = configure(EventAppendMode.QUICK, true)
        assertEquals(EventAppendMode.QUICK, store.options.events.appendMode)
        assertTrue(store.options.events.useExclusiveLockOnConcurrentAppends)

        val defaults = storeOptions { }
        assertEquals(EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS, defaults.options.events.appendMode)
        assertFalse(defaults.options.events.useExclusiveLockOnConcurrentAppends)

        val refused = assertThrows(IllegalArgumentException::class.java) { storeOptions { options -> options.events { it.appendMode(EventAppendMode.RICH) } } }
        assertTrue(refused.message!!.contains("Rich append is not supported"), refused.message)
    }
}
