package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.projections.Aggregate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** Marten's `Quest` for a store whose streams are named by a string. */
@Aggregate
class KeyedQuest {
    var id: String = ""
    var name: String = ""
    val members: MutableList<String> = ArrayList()

    fun apply(e: QuestStarted) { name = e.name }
    fun apply(e: MembersJoined) { members.addAll(e.members) }
    fun apply(e: MembersDeparted) { members.removeAll(e.members) }
}

/**
 * Capturing events and fetching the stream back (#43), for one stream identity: Marten 10.7.0's
 * `end_to_end_event_capture_and_fetching_the_stream.cs` and its twin `…_with_string_identifiers.cs`, by name.
 *
 * Marten's theories run each test for three append modes, two tenancy styles and several tenants. These are the
 * rows the JVM has now: the default append mode, a single tenant, with the events in the store's schema and in
 * another (Marten's `…_in_another_database_schema`), each under the default append mode and under `Quick`. The
 * rows that name tenants are in [ConjoinedEventTenancyTests] (#49), and the JVM has no `Rich` mode. Left for their nodes: the tests that read
 * with LINQ (`…_async_with_linq`, `query_before_saving`), and the two that compare with an inline snapshot
 * (`live_aggregate_equals_inlined_aggregate_without_hidden_contracts`,
 * `open_persisted_stream_in_new_store_with_same_settings`), whose inline half the snapshot tests cover.
 * Marten's `…_async` twins are the same call on the JVM, which has one.
 */
abstract class EndToEndEventCaptureTests(schema: String, private val identity: StreamIdentity, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private fun theStore(eventSchema: String? = null) = storeOptions { options ->
        options.events {
            it.streamIdentity(identity)
            it.addEventTypes(listOf(MembersJoined::class.java, MembersDeparted::class.java, QuestStarted::class.java))
            if (eventSchema != null) it.databaseSchemaName(eventSchema)
        }
    }

    /** Marten's `event_store`: the events in a schema apart from the store's, which keeps the system functions. */
    private val otherSchema = schema + "_events"

    private val eventRows = TestRows({ dataSource() }, { otherSchema })

    private fun dropOtherSchema() = TestSchemas.drop(dataSource(), otherSchema)

    private fun tableExists(schema: String, table: String): Boolean = dataSource().connection.use { connection ->
        connection.prepareStatement("select 1 from information_schema.tables where table_schema = ? and table_name = ?").use { statement ->
            statement.setString(1, schema)
            statement.setString(2, table)
            statement.executeQuery().use { it.next() }
        }
    }

    private fun newStream(): Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else UUID.randomUUID().toString()

    private fun DocumentSession.start(id: Any, vararg events: Any) {
        if (id is UUID) this.events.startStream(Quest::class.java, id, *events) else this.events.startStream(Quest::class.java, id as String, *events)
    }

    private fun DocumentSession.append(id: Any, vararg events: Any) {
        if (id is UUID) this.events.append(id, *events) else this.events.append(id as String, *events)
    }

    private fun QuerySession.fetch(id: Any): List<EventEnvelope<*>> =
        if (id is UUID) this.events.fetchStream(id) else this.events.fetchStream(id as String)

    private val joined get() = MembersJoined(members = listOf("Rand", "Matt", "Perrin", "Thom"))
    private val departed get() = MembersDeparted(members = listOf("Thom"))

    private fun shouldBeJoinedThenDeparted(streamEvents: List<EventEnvelope<*>>) {
        assertEquals(2, streamEvents.size)
        assertEquals(MembersJoined::class.java, streamEvents[0].data()!!.javaClass)
        assertEquals(1L, streamEvents[0].version())
        assertEquals(MembersDeparted::class.java, streamEvents[1].data()!!.javaClass)
        assertEquals(2L, streamEvents[1].version())
    }

    private fun shouldBeStartedJoinedThenDeparted(streamEvents: List<EventEnvelope<*>>) {
        assertEquals(3, streamEvents.size)
        assertEquals(QuestStarted::class.java, streamEvents[0].data()!!.javaClass)
        assertEquals(1L, streamEvents[0].version())
        assertEquals(MembersJoined::class.java, streamEvents[1].data()!!.javaClass)
        assertEquals(2L, streamEvents[1].version())
        assertEquals(MembersDeparted::class.java, streamEvents[2].data()!!.javaClass)
        assertEquals(3L, streamEvents[2].version())
    }

    // =========== Marten: EventSourcingTests/end_to_end_event_capture_and_fetching_the_stream[_with_string_identifiers].cs

    @Test
    fun capture_events_to_a_new_stream_and_fetch_the_events_back() {
        theStore()
        // Marten's Guid class lets the store pick the id; its string class names the stream
        val id: Any = if (identity == StreamIdentity.AS_GUID) session.events.startNewStream(Quest::class.java, joined, departed).id()
        else newStream().also { session.start(it, joined, departed) }
        session.saveChanges()

        val streamEvents = session.fetch(id)

        shouldBeJoinedThenDeparted(streamEvents)
        streamEvents.forEach { assertNotNull(it.timestamp()) }
    }

    @Test
    fun aggregate_stream_async_has_the_id() {
        theStore()
        val questId = newStream()
        session.start(questId, QuestStarted("Destroy the One Ring"), MembersJoined(1, "Hobbiton", listOf("Frodo", "Merry")))
        session.saveChanges()

        if (questId is UUID) {
            assertEquals(questId, session.events.aggregateStream(Quest::class.java, questId)!!.id)
        } else {
            assertEquals(questId, session.events.aggregateStream(KeyedQuest::class.java, questId as String)!!.id)
        }
    }

    @Test
    fun capture_events_to_a_new_stream_and_fetch_the_events_back_with_stream_id_provided() {
        theStore()
        val id = newStream()
        session.start(id, joined, departed)
        session.saveChanges()

        val streamEvents = session.fetch(id)

        shouldBeJoinedThenDeparted(streamEvents)
        streamEvents.forEach { assertTrue(it.sequence() > 0L) }
    }

    @Test
    fun capture_events_to_a_non_existing_stream_and_fetch_the_events_back() {
        theStore()
        val id = newStream()
        session.start(id, joined)
        session.append(id, departed)
        session.saveChanges()

        shouldBeJoinedThenDeparted(session.fetch(id))
    }

    @Test
    fun capture_events_to_an_existing_stream_and_fetch_the_events_back() {
        val store = theStore()
        val id = newStream()
        store.lightweightSession().use {
            it.start(id, QuestStarted())
            it.saveChanges()
        }

        store.lightweightSession().use {
            it.append(id, joined)
            it.append(id, departed)
            it.saveChanges()

            shouldBeStartedJoinedThenDeparted(it.fetch(id))
        }
    }

    // ---- the same with the events in another schema than the store's

    @Test
    fun capture_events_to_a_new_stream_and_fetch_the_events_back_in_another_database_schema() {
        dropOtherSchema()
        theStore(otherSchema)
        val id: Any = if (identity == StreamIdentity.AS_GUID) session.events.startNewStream(Quest::class.java, joined, departed).id()
        else newStream().also { session.start(it, joined, departed) }
        session.saveChanges()

        shouldBeJoinedThenDeparted(session.fetch(id))
        // the rows are in the events' schema, and the store's own has no event table
        assertEquals(2L, eventRows.count("mt_events"))
        assertEquals(1L, eventRows.count("mt_streams"))
        assertTrue(tableExists(otherSchema, "mt_events"))
        assertFalse(tableExists(schemaName, "mt_events"))
    }

    @Test
    fun capture_events_to_a_new_stream_and_fetch_the_events_back_with_stream_id_provided_in_another_database_schema() {
        dropOtherSchema()
        theStore(otherSchema)
        val id = newStream()
        session.start(id, joined, departed)
        session.saveChanges()

        val streamEvents = session.fetch(id)

        shouldBeJoinedThenDeparted(streamEvents)
        streamEvents.forEach { assertTrue(it.sequence() > 0L) }
    }

    @Test
    fun capture_events_to_a_non_existing_stream_and_fetch_the_events_back_in_another_database_schema() {
        dropOtherSchema()
        theStore(otherSchema)
        val id = newStream()
        session.start(id, joined)
        session.append(id, departed)
        session.saveChanges()

        shouldBeJoinedThenDeparted(session.fetch(id))
    }

    @Test
    fun capture_events_to_an_existing_stream_and_fetch_the_events_back_in_another_database_schema() {
        dropOtherSchema()
        val store = theStore(otherSchema)
        val id = newStream()
        store.lightweightSession().use {
            it.start(id, QuestStarted())
            it.saveChanges()
        }

        store.lightweightSession().use {
            // Marten's test appends both events in one call here
            it.append(id, joined, departed)
            it.saveChanges()

            shouldBeStartedJoinedThenDeparted(it.fetch(id))
        }

        // two streams' events in one save take the lock statement in the events' schema too
        val second = newStream()
        store.lightweightSession().use {
            it.append(id, joined)
            it.start(second, QuestStarted())
            it.saveChanges()
        }
        assertEquals(2L, eventRows.count("mt_streams"))
    }

    @Test
    fun assert_on_max_event_id_on_event_stream_append() {
        theStore()
        val id = newStream()
        session.start(id, QuestStarted())
        session.saveChanges()

        // Events are appended into the stream only if the maximum event id for the stream
        // would be 3 after the append operation.
        if (id is UUID) session.events.appendExpectingVersion(id, 3, joined, departed)
        else session.events.appendExpectingVersion(id as String, 3, joined, departed)
        session.saveChanges()

        shouldBeStartedJoinedThenDeparted(session.fetch(id))
    }
}

class EndToEndEventCaptureAndFetchingTheStreamTests : EndToEndEventCaptureTests("events_end_to_end", StreamIdentity.AS_GUID, EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class EndToEndEventCaptureAndFetchingTheStreamWithStringIdentifiersTests :
    EndToEndEventCaptureTests("events_end_to_end_string", StreamIdentity.AS_STRING, EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The same under the `Quick` append mode: the `Quick` rows of Marten's theories. */
class QuickEndToEndEventCaptureAndFetchingTheStreamTests :
    EndToEndEventCaptureTests("events_end_to_end_quick", StreamIdentity.AS_GUID, EventAppendMode.QUICK)

class QuickEndToEndEventCaptureAndFetchingTheStreamWithStringIdentifiersTests :
    EndToEndEventCaptureTests("events_end_to_end_string_quick", StreamIdentity.AS_STRING, EventAppendMode.QUICK)
