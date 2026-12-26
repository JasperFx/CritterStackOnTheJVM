package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.StreamState
import net.jasperfx.events.Tombstone
import net.jasperfx.events.UnknownEventTypeException
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.SingleConnectionDataSource
import net.jasperfx.marten.test.StoreContext
import net.jasperfx.marten.test.StoreFixture
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource

/** Marten's `fetching_stream_state.FooEvent`. */
class FooEvent

/** Marten's `fetching_stream_state.FooAggregate`. */
@Aggregate
class FooAggregate {
    var id: UUID = UUID(0L, 0L)
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: FooEvent) { count++ }
}

/** A type some events are and others are not, for a load that names a supertype. */
interface Slaying { val name: String }

class GiantSlayed(override var name: String = "") : Slaying

/**
 * The reads of a stream, of a stream's state and of one event (#44), in the schema `events_stream_reads`:
 * `fetchStream` with its bounds, `fetchStreamState`, `load(eventId)` and `load(type, eventId)`. Marten 10.7.0's
 * tests by name, each under the file it is from, and the JVM's own for what Marten's results were measured to be
 * (the throwaway console of the node's plan; each statement is Marten's, and each call one round trip there too).
 *
 * - `EventSourcingTests/fetching_stream_state.cs`: both classes of state facts and
 *   `fetching_stream_state_before_aggregator_is_registered`. The facts that read through a batch are the batched
 *   reads' (the node's second push).
 * - `EventSourcingTests/fetch_a_single_event_with_metadata.cs`, less `fetch_in_batch_query`.
 * - `EventSourcingTests/event_storage_stream_state_selector.cs`.
 * - `EventSourcingTests/Bugs/Bug_2011_streams_should_be_getting_correct_timestamp`.
 *
 * Marten runs these on its default append mode alone. Here each runs under the default mode and under `Quick` (a
 * leaf class each): a read is the same statement in both, over rows the two modes write differently.
 */
abstract class EventStreamReadTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private val joined = MembersJoined(members = listOf("Rand", "Matt", "Perrin", "Thom"))
    private val departed = MembersDeparted(members = listOf("Thom"))

    private fun stringStore(): DocumentStore = storeOptions { options -> options.events { it.streamIdentity(StreamIdentity.AS_STRING) } }

    /** A stream of four events, each from a save of its own, so that each has a time of its own. */
    private fun streamOfFour(store: DocumentStore = this.store): UUID {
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

    /** A stream with no aggregate type, started and saved by the test's session. */
    private fun newStream(vararg events: Any): UUID = UUID.randomUUID().also { session.events.startStream(it, *events) }

    private fun versions(events: List<net.jasperfx.events.EventEnvelope<*>>): List<Long> = events.map { it.version() }

    // =========== Marten: fetching_stream_state.cs, fetching_stream_state_before_aggregator_is_registered

    @Test
    fun bug_705_order_of_operation() {
        storeOptions { it.projections { p -> p.add(QuestPartyProjection(), ProjectionLifecycle.LIVE) } }
        val streamId = UUID.randomUUID()

        store.lightweightSession().use { session ->
            session.events.startStream(QuestParty::class.java, streamId, joined, departed)
            session.saveChanges()
        }

        store.lightweightSession().use { query ->
            val state = query.events.fetchStreamState(streamId)
            val aggregate = query.events.aggregateStream(QuestParty::class.java, streamId)

            assertNotNull(state)
            assertNotNull(aggregate)
        }
    }

    @Test
    fun other_try() {
        val streamId = UUID.randomUUID()
        val first = storeOptions { options -> options.events { it.addEventType(FooEvent::class.java) } }
        first.lightweightSession().use { session ->
            session.events.startStream(FooAggregate::class.java, streamId, FooEvent())
            session.saveChanges()
        }

        val second = separateStore { options ->
            inThisMode(options).events { it.addEventType(FooEvent::class.java) }
            options.projections { p -> p.liveStreamAggregation(FooAggregate::class.java) }
        }

        second.lightweightSession().use { session ->
            val state = session.events.fetchStreamState(streamId)
            val aggregate = session.events.aggregateStream(FooAggregate::class.java, streamId)

            // the JVM's own: the store that never started such a stream finds the type among its projections
            assertEquals(FooAggregate::class.java, state!!.aggregateType())
            assertEquals(1, aggregate!!.count)
        }
    }

    // =========== Marten: fetching_stream_state.cs, fetching_stream_state

    @Test
    fun can_fetch_the_stream_version_and_aggregate_type() {
        val theStreamId = session.events.startNewStream(Quest::class.java, joined, departed).id()
        session.saveChanges()

        val state = session.events.fetchStreamState(theStreamId)

        assertNotNull(state)
        assertEquals(theStreamId, state!!.id())
        assertNull(state.key())
        assertEquals(2L, state.version())
        assertEquals(Quest::class.java, state.aggregateType())
        assertNotEquals(Instant.MIN, state.lastTimestamp())
        assertNotEquals(Instant.MIN, state.created())
        assertFalse(state.isArchived)
        assertEquals(0L, state.compactedVersion())
    }

    // =========== Marten: fetching_stream_state.cs, fetching_stream_state_string_id

    @Test
    fun can_fetch_the_stream_version_and_aggregate_type_for_a_string_key() {
        stringStore()
        val theStreamKey = UUID.randomUUID().toString()
        session.events.startStream(Quest::class.java, theStreamKey, joined, departed)
        session.saveChanges()

        val state = session.events.fetchStreamState(theStreamKey)

        assertNotNull(state)
        assertEquals(theStreamKey, state!!.key())
        assertNull(state.id())
        assertEquals(2L, state.version())
        assertEquals(Quest::class.java, state.aggregateType())
        assertNotEquals(Instant.MIN, state.lastTimestamp())
        assertNotEquals(Instant.MIN, state.created())
    }

    @Test
    fun call_fetch_stream_state_on_new_stream() {
        val id = store.lightweightSession().use { session ->
            session.events.startNewStream(Quest::class.java, joined, departed).id().also { session.saveChanges() }
        }

        val store2 = separateStore(::inThisMode)
        store2.lightweightSession().use { session ->
            val state = session.events.fetchStreamState(id)
            assertEquals(2L, state!!.version())
        }
    }

    // =========== Marten: fetch_a_single_event_with_metadata.cs

    private val started = QuestStarted(name = "Find the Orb")
    private val joinedAtTheFarm = MembersJoined(day = 2, location = "Faldor's Farm", members = listOf("Garion", "Polgara", "Belgarath"))
    private val slayed1 = MonsterSlayed(name = "Troll")
    private val slayed2 = MonsterSlayed(name = "Dragon")
    private val joined2 = MembersJoined(day = 5, location = "Sendaria", members = listOf("Silk", "Barak"))

    @Test
    fun fetch_with_metadata_asynchronously() {
        storeOptions { options -> options.events { it.headersEnabled(true).causationIdEnabled(true).correlationIdEnabled(true) } }

        session.correlationId = "The Correlation"
        session.causationId = "The Cause"
        session.lastModifiedBy = "Last Person"
        session.setHeader("HeaderKey", "HeaderValue")

        val streamId = session.events.startNewStream(QuestParty::class.java, started, joinedAtTheFarm, slayed1, slayed2, joined2).id()
        session.saveChanges()

        val events = session.events.fetchStream(streamId)
        assertEquals(5, events.size)
        for (e in events) {
            assertEquals("HeaderValue", e.headers()!!["HeaderKey"])
            assertEquals("The Correlation", e.correlationId())
            assertEquals("The Cause", e.causationId())
        }

        // the JVM's own: a load by id reads the same metadata
        val one = session.events.load(events[2].id())!!
        assertEquals("HeaderValue", one.headers()!!["HeaderKey"])
        assertEquals("The Correlation", one.correlationId())
        assertEquals("The Cause", one.causationId())
    }

    @Test
    fun fetch_asynchronously() {
        val streamId = session.events.startNewStream(QuestParty::class.java, started, joinedAtTheFarm, slayed1, slayed2, joined2).id()
        session.saveChanges()

        val events = session.events.fetchStream(streamId)

        assertNull(session.events.load(UUID.randomUUID()))
        assertNull(session.events.load(MonsterSlayed::class.java, UUID.randomUUID()))

        // Knowing the event type
        val slayed1_2 = session.events.load(MonsterSlayed::class.java, events[2].id())!!
        assertEquals(3L, slayed1_2.version())
        assertEquals("Troll", slayed1_2.data().name)

        // Not knowing the event type
        val slayed1_3 = session.events.load(events[2].id())!!
        assertEquals(3L, slayed1_3.version())
        assertEquals("Troll", assertInstanceOf(MonsterSlayed::class.java, slayed1_3.data()).name)

        // Kotlin's reified form of the first
        val slayed2_2 = session.events.load<MonsterSlayed>(events[3].id())!!
        assertEquals("Dragon", slayed2_2.data().name)
    }

    // =========== Marten: event_storage_stream_state_selector.cs

    /**
     * Marten drives its selector over a command it builds from `StreamStateSelectSql`. The JVM's selector is not
     * public, so the same columns are read from the row with plain JDBC and compared with what the state holds.
     */
    @Test
    fun selector_round_trips_a_real_stream_row() {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(Quest::class.java, streamId, QuestStarted(name = "selector smoke test"))
            session.saveChanges()
        }

        val expected = store.lightweightSession().use { it.events.fetchStreamState(streamId) }
        assertNotNull(expected)

        val row = rows.select("id, version, type, timestamp, created, is_archived, compacted_version", "mt_streams", "where id = ?", streamId).single()
        assertEquals(row[0], expected!!.id())
        assertEquals(row[1], expected.version())
        assertEquals(row[2], store.events.registry.aggregateAliasFor(expected.aggregateType()))
        assertEquals((row[3] as Timestamp).toInstant(), expected.lastTimestamp())
        assertEquals((row[4] as Timestamp).toInstant(), expected.created())
        assertEquals(row[5], expected.isArchived)
        assertEquals(row[6], expected.compactedVersion())
    }

    /** The statement is Marten's `StreamStateSql` with its `where`, as the store's observer hears it. */
    @Test
    fun select_sql_includes_the_columns_the_selector_reads() {
        session.events.fetchStreamState(UUID.randomUUID())
        sql.clear()
        session.events.fetchStreamState(UUID.randomUUID())

        val statement = sql.statements().single()
        // Marten's text, around the table's name as the store writes it
        val select = "select id, version, type, timestamp, created, is_archived, compacted_version from "
        assertTrue(statement.startsWith(select), statement)
        assertEquals(rows.table("mt_streams").toString(), statement.removePrefix(select).removeSuffix(" where id = ?"), statement)
    }

    // =========== Marten: Bug_2011_streams_should_be_getting_correct_timestamp

    @Test
    fun capture_multiple_streams_and_check_created() {
        val streams = List(4) { UUID.randomUUID() }
        val pauses = listOf(25L, 500L, 500L, 0L)

        for ((i, stream) in streams.withIndex()) {
            session.events.append(stream, QuestStarted(name = "Stream " + (i + 1)))
            session.saveChanges()
            Thread.sleep(pauses[i])
        }

        val dates = streams.map { session.events.fetchStreamState(it)!!.created() }
        assertEquals(4, dates.distinct().size)
    }

    // =========== the JVM's own: the bounds of fetchStream, each as Marten 10.7.0 was measured to read them

    @Test
    fun a_version_bound_is_the_last_version_read_and_a_from_version_the_first() {
        val streamId = streamOfFour()

        assertEquals(listOf(1L, 2L), versions(session.events.fetchStream(streamId, 2)))
        assertEquals(listOf(3L, 4L), versions(session.events.fetchStream(streamId, fromVersion = 3)))
        assertEquals(listOf(2L, 3L), versions(session.events.fetchStream(streamId, 3, fromVersion = 2)))
        assertEquals(listOf(3L), versions(session.events.fetchStream(streamId, 3, null, 3)))
        // a window that ends before it starts holds nothing
        assertTrue(session.events.fetchStream(streamId, 2, fromVersion = 3).isEmpty())
    }

    @Test
    fun zero_is_no_bound_and_a_bound_past_the_stream_reads_all_of_it() {
        val streamId = streamOfFour()

        assertEquals(listOf(1L, 2L, 3L, 4L), versions(session.events.fetchStream(streamId, 0)))
        assertEquals(listOf(1L, 2L, 3L, 4L), versions(session.events.fetchStream(streamId, 0, null, 0)))
        assertEquals(listOf(1L, 2L, 3L, 4L), versions(session.events.fetchStream(streamId, 99)))
        assertTrue(session.events.fetchStream(streamId, fromVersion = 99).isEmpty())
    }

    /** Marten writes the comparison for any bound that is not zero: `version <= -1` finds nothing, `version >= -1` everything. */
    @Test
    fun a_negative_bound_is_compared_as_it_is() {
        val streamId = streamOfFour()

        assertTrue(session.events.fetchStream(streamId, -1).isEmpty())
        assertEquals(listOf(1L, 2L, 3L, 4L), versions(session.events.fetchStream(streamId, fromVersion = -1)))
    }

    @Test
    fun a_timestamp_bound_reads_the_events_stamped_no_later() {
        val streamId = streamOfFour()
        val all = session.events.fetchStream(streamId)
        val second = all[1].timestamp()
        assertTrue(all[2].timestamp().isAfter(second), "each save has a time of its own")

        // inclusive, as Marten's `d.timestamp <= ?`
        assertEquals(listOf(1L, 2L), versions(session.events.fetchStream(streamId, timestamp = second)))
        assertEquals(listOf(1L), versions(session.events.fetchStream(streamId, timestamp = second.minus(1, ChronoUnit.MICROS))))
        assertTrue(session.events.fetchStream(streamId, timestamp = all[0].timestamp().minus(1, ChronoUnit.MICROS)).isEmpty())
        assertEquals(listOf(1L, 2L, 3L, 4L), versions(session.events.fetchStream(streamId, timestamp = all[3].timestamp())))
    }

    /** The bound is cut to microseconds as Npgsql cuts the ticks it binds, toward the earlier microsecond. */
    @Test
    fun a_timestamp_bound_is_cut_to_the_microsecond_the_column_holds() {
        val streamId = streamOfFour()
        val second = session.events.fetchStream(streamId)[1].timestamp()
        assertEquals(0, second.nano % 1000, "a stored time is whole microseconds")

        assertEquals(listOf(1L, 2L), versions(session.events.fetchStream(streamId, timestamp = second.plusNanos(999))))
        assertEquals(listOf(1L), versions(session.events.fetchStream(streamId, timestamp = second.minusNanos(1))))
    }

    @Test
    fun the_bounds_combine() {
        val streamId = streamOfFour()
        val all = session.events.fetchStream(streamId)

        assertEquals(listOf(2L, 3L), versions(session.events.fetchStream(streamId, 0, all[2].timestamp(), 2)))
        assertEquals(listOf(1L, 2L), versions(session.events.fetchStream(streamId, 3, all[1].timestamp(), 0)))
        assertEquals(listOf(2L), versions(session.events.fetchStream(streamId, 2, all[3].timestamp(), 2)))
    }

    /** A time no `DateTimeOffset` holds is the column's own extreme: before every event, or after every event. */
    @Test
    fun a_timestamp_bound_beyond_the_years_a_column_holds() {
        val streamId = streamOfFour()

        assertTrue(session.events.fetchStream(streamId, timestamp = Instant.MIN).isEmpty())
        assertEquals(4, session.events.fetchStream(streamId, timestamp = Instant.MAX).size)
        assertEquals(4, session.events.fetchStream(streamId, timestamp = OffsetDateTime.parse("9999-12-31T23:59:59.999999Z").toInstant()).size)
    }

    @Test
    fun the_bounds_of_a_string_key_are_the_same() {
        stringStore()
        val key = "trip-" + UUID.randomUUID()
        session.events.startStream(key, AEvent(), BEvent(), CEvent(), DEvent())
        session.saveChanges()
        val all = session.events.fetchStream(key)

        assertEquals(listOf(1L, 2L), versions(session.events.fetchStream(key, 2)))
        assertEquals(listOf(3L, 4L), versions(session.events.fetchStream(key, fromVersion = 3)))
        assertEquals(listOf(2L, 3L), versions(session.events.fetchStream(key, 3, all[3].timestamp(), 2)))
        assertTrue(session.events.fetchStream(key, timestamp = all[0].timestamp().minus(1, ChronoUnit.MICROS)).isEmpty())
        for (event in all) {
            assertEquals(key, event.streamKey())
            assertNull(event.streamId())
        }
    }

    @Test
    fun a_stream_that_is_not_stored_is_empty_and_has_no_state() {
        assertTrue(session.events.fetchStream(UUID.randomUUID()).isEmpty())
        assertTrue(session.events.fetchStream(UUID.randomUUID(), 3, Instant.now(), 1).isEmpty())
        assertNull(session.events.fetchStreamState(UUID.randomUUID()))

        stringStore()
        assertTrue(session.events.fetchStream("nobody").isEmpty())
        assertNull(session.events.fetchStreamState("nobody"))
    }

    @Test
    fun a_query_session_and_a_document_session_read_the_same() {
        val streamId = streamOfFour()

        store.querySession().use { query ->
            val events = query.events.fetchStream(streamId, 3, fromVersion = 2)
            assertEquals(listOf(2L, 3L), versions(events))
            assertEquals(4L, query.events.fetchStreamState(streamId)!!.version())
            assertInstanceOf(BEvent::class.java, query.events.load(events[0].id())!!.data())
            assertInstanceOf(CEvent::class.java, query.events.load(CEvent::class.java, events[1].id())!!.data())
        }
        store.identitySession().use { identity ->
            assertEquals(4, identity.events.fetchStream(streamId).size)
            assertEquals(4L, identity.events.fetchStreamState(streamId)!!.version())
        }
    }

    /** What a session has queued and not saved is not read: a read is the stored rows. */
    @Test
    fun a_read_does_not_see_the_sessions_own_pending_events() {
        val streamId = streamOfFour()
        session.events.append(streamId, EEvent())

        assertEquals(4, session.events.fetchStream(streamId).size)
        assertEquals(4L, session.events.fetchStreamState(streamId)!!.version())

        session.saveChanges()
        assertEquals(5, session.events.fetchStream(streamId).size)
        assertEquals(5L, session.events.fetchStreamState(streamId)!!.version())
    }

    @Test
    fun a_closed_session_reads_nothing() {
        val closed = store.querySession().also { it.close() }

        assertThrows(IllegalStateException::class.java) { closed.events.fetchStream(UUID.randomUUID(), 2) }
        assertThrows(IllegalStateException::class.java) { closed.events.fetchStreamState(UUID.randomUUID()) }
        assertThrows(IllegalStateException::class.java) { closed.events.load(UUID.randomUUID()) }
        assertThrows(IllegalStateException::class.java) { closed.events.load(AEvent::class.java, UUID.randomUUID()) }
    }

    // =========== the JVM's own: the stream's state

    @Test
    fun the_state_of_a_stream_with_no_type_or_with_a_type_nobody_knows_has_no_aggregate_type() {
        val untyped = UUID.randomUUID()
        val unknown = UUID.randomUUID()
        session.events.startStream(untyped, AEvent())
        session.events.startStream(Quest::class.java, unknown, QuestStarted("Away"))
        session.saveChanges()
        assertEquals(1, rows.update("mt_streams", "type = ?", "where id = ?", "written_elsewhere", unknown))

        val state = session.events.fetchStreamState(untyped)!!
        assertNull(state.aggregateType())
        assertEquals(1L, state.version())

        // never an error: the version and the times of a stream another deployment typed are still read
        val other = session.events.fetchStreamState(unknown)!!
        assertNull(other.aggregateType())
        assertEquals(1L, other.version())
    }

    @Test
    fun the_state_holds_when_the_stream_was_started_and_when_it_was_last_appended_to() {
        val streamId = streamOfFour()
        val events = session.events.fetchStream(streamId)

        val state = session.events.fetchStreamState(streamId)!!
        val row = rows.select("timestamp, created", "mt_streams", "where id = ?", streamId).single()
        assertEquals((row[0] as Timestamp).toInstant(), state.lastTimestamp())
        assertEquals((row[1] as Timestamp).toInstant(), state.created())
        assertTrue(!state.lastTimestamp().isBefore(state.created()))
        assertEquals(events.size.toLong(), state.version())
    }

    /** Marten 10.7.0, measured: the state of an archived stream is read, and says so. */
    @Test
    fun an_archived_stream_has_a_state_that_says_so_and_no_events_to_fetch() {
        val streamId = streamOfFour()
        val first = session.events.fetchStream(streamId)[0]
        assertEquals(1, rows.update("mt_streams", "is_archived = TRUE", "where id = ?", streamId))
        assertEquals(4, rows.update("mt_events", "is_archived = TRUE", "where stream_id = ?", streamId))

        assertTrue(session.events.fetchStream(streamId).isEmpty())
        assertTrue(session.events.fetchStream(streamId, 2).isEmpty())

        val state = session.events.fetchStreamState(streamId)!!
        assertTrue(state.isArchived)
        assertEquals(4L, state.version())

        // an id names one row, archived or not
        val loaded = session.events.load(first.id())!!
        assertTrue(loaded.isArchived)
        assertEquals(1L, loaded.version())
    }

    @Test
    fun a_skipped_event_is_left_out_of_its_stream_and_still_loaded_by_its_id() {
        val streamId = streamOfFour()
        val third = session.events.fetchStream(streamId)[2]
        assertEquals(1, rows.update("mt_events", "is_skipped = TRUE", "where id = ?", third.id()))

        assertEquals(listOf(1L, 2L, 4L), versions(session.events.fetchStream(streamId)))
        assertEquals(listOf(2L, 4L), versions(session.events.fetchStream(streamId, fromVersion = 2)))
        assertEquals(3L, session.events.load(third.id())!!.version())
        // the stream's row is not the events': the version stays
        assertEquals(4L, session.events.fetchStreamState(streamId)!!.version())
    }

    // =========== the JVM's own: the other identity's id. The behaviour follows Marten 10.7.0 (the owner's answer on
    // the node: follow Marten, no guard beyond it). The missing guard is filed upstream as JasperFx/marten#6462:
    // revisit these two tests when a Marten release with that fix is taken.

    /** Marten binds the empty Guid for a key against a store of Guid ids, and finds nothing. The JVM sends nothing. */
    @Test
    fun the_state_of_a_key_on_a_store_of_guid_ids_is_null_and_sends_nothing() {
        streamOfFour()

        assertEquals(0, WireCounter.roundTripsOf { assertNull(session.events.fetchStreamState("a-key")) })
    }

    /** Marten fails in its driver (`InvalidOperationException`, a parameter with no value); the JVM in its guard. */
    @Test
    fun the_state_of_a_guid_on_a_store_of_string_keys_is_refused() {
        stringStore()

        val refused = assertThrows(IllegalStateException::class.java) { session.events.fetchStreamState(UUID.randomUUID()) }
        assertTrue(refused.message!!.contains("AS_STRING"), refused.message)
    }

    // =========== the JVM's own: one event by its id

    @Test
    fun a_loaded_event_is_the_row_the_stream_read_gives() {
        storeOptions { options -> options.events { it.enableAllMetadata() } }
        session.correlationId = "correlation"
        session.causationId = "causation"
        session.lastModifiedBy = "somebody"
        session.setHeader("origin", "a test")
        val streamId = session.events.startNewStream(Quest::class.java, started, slayed1).id()
        session.saveChanges()

        for (fetched in session.events.fetchStream(streamId)) {
            val loaded = session.events.load(fetched.id())!!
            assertEquals(fetched.id(), loaded.id())
            assertEquals(fetched.version(), loaded.version())
            assertEquals(fetched.sequence(), loaded.sequence())
            assertEquals(fetched.streamId(), loaded.streamId())
            assertEquals(fetched.timestamp(), loaded.timestamp())
            assertEquals(fetched.tenantId(), loaded.tenantId())
            assertEquals(fetched.eventTypeName(), loaded.eventTypeName())
            assertEquals(fetched.correlationId(), loaded.correlationId())
            assertEquals(fetched.causationId(), loaded.causationId())
            assertEquals(fetched.userName(), loaded.userName())
            assertEquals(fetched.headers(), loaded.headers())
            assertEquals(fetched.isArchived, loaded.isArchived)
            assertSame(fetched.data()!!.javaClass, loaded.data()!!.javaClass)
        }
    }

    /** Marten's `As<IEvent<T>>()` fails with `InvalidCastException`; the JVM's twin names both types. */
    @Test
    fun a_typed_load_of_an_event_of_another_type_is_refused() {
        val streamId = newStream(started, slayed1)
        session.saveChanges()
        val startedEvent = session.events.fetchStream(streamId)[0]

        val refused = assertThrows(ClassCastException::class.java) { session.events.load(MonsterSlayed::class.java, startedEvent.id()) }

        assertTrue(refused.message!!.contains(QuestStarted::class.java.name), refused.message)
        assertTrue(refused.message!!.contains(MonsterSlayed::class.java.name), refused.message)
        assertFalse(refused.message!!.contains("Find the Orb"), "the message never holds the event's data")
    }

    @Test
    fun a_typed_load_takes_a_type_the_event_is_an_instance_of() {
        val streamId = newStream(GiantSlayed("Blunderbore"), slayed1)
        session.saveChanges()
        val events = session.events.fetchStream(streamId)

        assertEquals("Blunderbore", session.events.load(Slaying::class.java, events[0].id())!!.data().name)
        assertInstanceOf(MonsterSlayed::class.java, session.events.load(Any::class.java, events[1].id())!!.data())
        assertThrows(ClassCastException::class.java) { session.events.load(Slaying::class.java, events[1].id()) }
        // a supertype names no alias: asking for one registers nothing
        assertFalse(store.events.registry.isEventTypeRegistered(Slaying::class.java))
    }

    /** Marten's `LoadAsync<T>` adds `T` to the event types before it reads: a store that never appended one reads it. */
    @Test
    fun a_typed_load_registers_the_type_it_names() {
        val streamId = newStream(started, slayed1)
        session.saveChanges()
        val slayedId = session.events.fetchStream(streamId)[1].id()
        // as another runtime writes the row: the alias, and no class name of the JVM's
        assertEquals(2, rows.update("mt_events", "mt_dotnet_type = null", "where stream_id = ?", streamId))

        val other = separateStore(::inThisMode)
        other.querySession().use { query ->
            assertThrows(UnknownEventTypeException::class.java) { query.events.load(slayedId) }
            assertEquals("Troll", query.events.load(MonsterSlayed::class.java, slayedId)!!.data().name)
            // and from then on the store knows the alias
            assertInstanceOf(MonsterSlayed::class.java, query.events.load(slayedId)!!.data())
        }
    }

    // =========== the JVM's own: a row whose type the store has to find

    @Test
    fun a_row_with_no_stored_class_name_is_read_by_its_alias_on_every_read() {
        val streamId = newStream(started, slayed1)
        session.saveChanges()
        assertEquals(2, rows.update("mt_events", "mt_dotnet_type = null", "where stream_id = ?", streamId))

        val events = session.events.fetchStream(streamId, 2)
        assertEquals(listOf<Class<*>>(QuestStarted::class.java, MonsterSlayed::class.java), events.map { it.data()!!.javaClass })
        assertInstanceOf(QuestStarted::class.java, session.events.load(events[0].id())!!.data())
        assertEquals("Troll", session.events.load(MonsterSlayed::class.java, events[1].id())!!.data().name)
    }

    @Test
    fun a_row_of_a_type_nobody_knows_fails_a_load_as_it_fails_a_stream_read() {
        val streamId = newStream(started, slayed1)
        session.saveChanges()
        val events = session.events.fetchStream(streamId)
        assertEquals(1, rows.update("mt_events", "mt_dotnet_type = null, type = ?", "where id = ?", "written_elsewhere", events[1].id()))

        val fromLoad = assertThrows(UnknownEventTypeException::class.java) { session.events.load(events[1].id()) }
        assertEquals("written_elsewhere", fromLoad.eventTypeName())
        assertEquals(events[1].sequence(), fromLoad.sequence())
        assertThrows(UnknownEventTypeException::class.java) { session.events.load(MonsterSlayed::class.java, events[1].id()) }
        assertThrows(UnknownEventTypeException::class.java) { session.events.fetchStream(streamId, fromVersion = 2) }

        // a bound that leaves the row out reads the rest, and the stream's state reads no event
        assertEquals(listOf(1L), versions(session.events.fetchStream(streamId, 1)))
        assertInstanceOf(QuestStarted::class.java, session.events.load(events[0].id())!!.data())
        assertEquals(2L, session.events.fetchStreamState(streamId)!!.version())
    }

    // =========== the JVM's own: the tombstone stream (Marten's appending_events_workflow_specs reads it this way)

    private fun the_tombstone_stream_is_read_as_any_stream(identity: StreamIdentity) {
        val store = storeOptions { options -> options.events { it.streamIdentity(identity) } }
        store.lightweightSession().use { session ->
            if (identity == StreamIdentity.AS_GUID) session.events.append(UUID.randomUUID(), AEvent(), BEvent(), CEvent())
            else session.events.append(UUID.randomUUID().toString(), AEvent(), BEvent(), CEvent())
            session.queueOperation(FailingOperation())
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
        }
        assertTrue(store.tombstones.awaitPending())

        store.querySession().use { query ->
            val state: StreamState
            val events: List<net.jasperfx.events.EventEnvelope<*>>
            if (identity == StreamIdentity.AS_GUID) {
                state = query.events.fetchStreamState(store.events.tombstoneStreamId)!!
                events = query.events.fetchStream(store.events.tombstoneStreamId)
                assertEquals(store.events.tombstoneStreamId, state.id())
            } else {
                state = query.events.fetchStreamState(Tombstone.STREAM_KEY)!!
                events = query.events.fetchStream(Tombstone.STREAM_KEY)
                assertEquals(Tombstone.STREAM_KEY, state.key())
            }

            // Marten's row: version 0 and no type, whatever is under it
            assertEquals(0L, state.version())
            assertNull(state.aggregateType())
            assertFalse(state.isArchived)

            assertEquals(3, events.size)
            for (event in events) {
                assertInstanceOf(Tombstone::class.java, event.data())
                assertEquals("tombstone", event.eventTypeName())
                // the version is the sequence, and the time the column's `-infinity`: .NET's DateTimeOffset.MinValue
                assertEquals(event.sequence(), event.version())
                assertEquals(OffsetDateTime.parse("0001-01-01T00:00:00Z").toInstant(), event.timestamp())
                assertInstanceOf(Tombstone::class.java, query.events.load(event.id())!!.data())
                assertInstanceOf(Tombstone::class.java, query.events.load(Tombstone::class.java, event.id())!!.data())
            }
            // every tombstone is stamped before any bound
            val bounded = if (identity == StreamIdentity.AS_GUID) query.events.fetchStream(store.events.tombstoneStreamId, timestamp = Instant.MIN)
            else query.events.fetchStream(Tombstone.STREAM_KEY, timestamp = Instant.MIN)
            assertEquals(3, bounded.size)
        }
    }

    @Test fun the_tombstone_stream_is_read_as_any_stream_for_guid_ids() = the_tombstone_stream_is_read_as_any_stream(StreamIdentity.AS_GUID)

    @Test fun the_tombstone_stream_is_read_as_any_stream_for_string_keys() = the_tombstone_stream_is_read_as_any_stream(StreamIdentity.AS_STRING)

    // =========== the JVM's own: a store with no event tables, under each auto-create setting (measured on Marten)

    private fun emptyStore(autoCreate: AutoCreate): DocumentStore = storeOptions { it.autoCreate(autoCreate) }

    private fun eventTables(): Long = dataSource().connection.use { connection ->
        connection.prepareStatement("select count(*) from information_schema.tables where table_schema = ? and table_name in ('mt_events', 'mt_streams')").use {
            it.setString(1, schemaName)
            it.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    private fun a_read_creates_the_event_tables_and_finds_nothing(autoCreate: AutoCreate, read: (DocumentStore) -> Any?) {
        val store = emptyStore(autoCreate)
        assertEquals(0L, eventTables())

        val result = read(store)

        assertTrue(result == null || (result as List<*>).isEmpty())
        assertEquals(2L, eventTables())
    }

    @Test
    fun a_read_on_a_store_with_no_event_tables_creates_them_where_the_store_may() {
        for (autoCreate in listOf<AutoCreate>(AutoCreate.CREATE_ONLY, AutoCreate.CREATE_OR_UPDATE, AutoCreate.ALL)) {
            a_read_creates_the_event_tables_and_finds_nothing(autoCreate) { s -> s.querySession().use { it.events.fetchStream(UUID.randomUUID(), 2) } }
            a_read_creates_the_event_tables_and_finds_nothing(autoCreate) { s -> s.querySession().use { it.events.fetchStreamState(UUID.randomUUID()) } }
            a_read_creates_the_event_tables_and_finds_nothing(autoCreate) { s -> s.querySession().use { it.events.load(UUID.randomUUID()) } }
            a_read_creates_the_event_tables_and_finds_nothing(autoCreate) { s -> s.querySession().use { it.events.load(AEvent::class.java, UUID.randomUUID()) } }
        }
    }

    /** Marten: the server's 42P01 as it comes (a `PostgresException`, in no exception of Marten's). The JVM: the driver's, the same way. */
    @Test
    fun a_read_on_a_store_with_no_event_tables_that_may_create_nothing_fails_over_the_missing_table() {
        val store = emptyStore(AutoCreate.NONE)

        val reads = listOf<(net.jasperfx.marten.QuerySession) -> Any?>(
            { it.events.fetchStream(UUID.randomUUID()) },
            { it.events.fetchStreamState(UUID.randomUUID()) },
            { it.events.load(UUID.randomUUID()) },
            { it.events.load(AEvent::class.java, UUID.randomUUID()) },
        )
        for (read in reads) {
            val failure = store.querySession().use { query -> assertThrows(SQLException::class.java) { read(query) } }
            assertEquals("42P01", failure.sqlState)
        }
        assertEquals(0L, eventTables())
    }
}

class EventStreamReadTests : EventStreamReadTestsBase("events_stream_reads", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class QuickEventStreamReadTests : EventStreamReadTestsBase("events_stream_reads_quick", EventAppendMode.QUICK)

/**
 * What a read of events sends, counted on the wire (#44), over ONE connection, in the schema
 * `events_read_round_trips`: each call is one round trip, the statement Marten 10.7.0 sends for it in one command,
 * and a read-committed session holds no connection afterwards.
 */
class EventStreamReadRoundTripTests : StoreContext<EventStreamReadRoundTripsFixture>(EventStreamReadRoundTripsFixture::class.java) {
    private fun stored(): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use {
            it.events.startStream(Quest::class.java, id, QuestStarted("Away"), MonsterSlayed("Troll"), AEvent())
            it.saveChanges()
        }
    }

    private fun oneRoundTrip(what: String, work: () -> Unit) {
        WireCounter().use { wire ->
            work()
            assertEquals(1, wire.roundTrips(), what + ":\n" + wire.messages().joinToString("\n"))
        }
    }

    @Test
    fun every_read_is_one_round_trip_on_a_query_session() {
        val id = stored()
        store.querySession().use { query ->
            lateinit var events: List<net.jasperfx.events.EventEnvelope<*>>
            oneRoundTrip("a stream") { events = query.events.fetchStream(id) }
            oneRoundTrip("a stream up to a version") { query.events.fetchStream(id, 2) }
            oneRoundTrip("a stream within every bound") { query.events.fetchStream(id, 3, Instant.now(), 2) }
            oneRoundTrip("a stream that is not stored") { query.events.fetchStream(UUID.randomUUID()) }
            oneRoundTrip("a stream's state") { assertEquals(3L, query.events.fetchStreamState(id)!!.version()) }
            oneRoundTrip("the state of a stream that is not stored") { assertNull(query.events.fetchStreamState(UUID.randomUUID())) }
            oneRoundTrip("an event") { assertNotNull(query.events.load(events[0].id())) }
            oneRoundTrip("an event of a type") { assertNotNull(query.events.load(MonsterSlayed::class.java, events[1].id())) }
            oneRoundTrip("an event that is not stored") { assertNull(query.events.load(UUID.randomUUID())) }
            assertEquals(9, query.requestCount)
        }
    }

    @Test
    fun every_read_is_one_round_trip_on_a_document_session_which_holds_no_connection_between_them() {
        val id = stored()
        store.lightweightSession().use { session ->
            val before = fixture.connection.checkouts()
            lateinit var events: List<net.jasperfx.events.EventEnvelope<*>>
            oneRoundTrip("a stream") { events = session.events.fetchStream(id, fromVersion = 2) }
            oneRoundTrip("a stream's state") { session.events.fetchStreamState(id) }
            oneRoundTrip("an event") { session.events.load(events[0].id()) }
            oneRoundTrip("an event of a type") { session.events.load(AEvent::class.java, events[1].id()) }
            // each read took the connection and gave it back
            assertEquals(before + 4, fixture.connection.checkouts())
            assertEquals(4, session.requestCount)
            assertFalse(session.pendingChanges.hasOutstandingWork())
        }
    }
}

class EventStreamReadRoundTripsFixture : StoreFixture("events_read_round_trips") {
    /** The one connection every session of the fixture's store works on. */
    val connection = SingleConnectionDataSource()

    override fun dataSource(): DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.events { it.addEventTypes(listOf(QuestStarted::class.java, MonsterSlayed::class.java, AEvent::class.java)) }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
        // the store's first use of the events checks their schema, on a connection of its own
        store.lightweightSession().use { it.events.startStream(UUID.randomUUID(), AEvent()); it.saveChanges() }
    }
}
