package net.jasperfx.marten.events

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.WireCounter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Optional
import java.util.UUID

/**
 * The reads with a stream id of the application's own type (#44), in the schema `events_wrapped_stream_id_reads`:
 * `fetchStream` with every bound, `fetchStreamState`, `aggregateStream`, the same reads in a batch and the two
 * stream query plans take a value of a type declared with `events.streamIdType(...)`, and read the stream the
 * value it wraps names. What the writes take (#43, [WrappedStreamIdTests]), the reads take. The JVM's own; Marten's
 * strong-typed ids are the model.
 *
 * **Only a `UUID`, a `String` or a value of a declared type is taken.** With a stream id parameter of any type, a
 * call that is a compile error against the `UUID` and `String` forms compiles (measured: the rows of the table on
 * the node's issue are the shapes below), and each is refused at the call, by its type, before anything is sent.
 * No such call reads another stream: a read has no events after the id for one to slide into the id's place.
 *
 * One event is loaded by its own id, a `UUID`, and by nothing else: `load` has no such form.
 */
class WrappedStreamIdReadTests : OneOffConfigurationsContext("events_wrapped_stream_id_reads") {

    private fun guidStore() = storeOptions { options ->
        options.events { it.streamIdType(TripId::class.java).streamIdType(TripRef::class.java).streamIdType(LooseTripId::class.java) }
    }

    private fun stringStore() = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING).streamIdType(TripKey::class.java) }
    }

    /** A stream of four events with a second stream beside it, so a read of the wrong stream shows. */
    private fun storedStreams(): Pair<UUID, UUID> {
        val id = UUID.randomUUID()
        val other = UUID.randomUUID()
        session.events.startStream(SimpleAggregate::class.java, TripId(id), AEvent(), BEvent(), BEvent(), CEvent())
        session.events.startStream(SimpleAggregate::class.java, other, CEvent())
        session.saveChanges()
        return id to other
    }

    private fun ids(events: List<EventEnvelope<*>>): List<UUID> = events.map { it.id() }

    private fun assertNotAStreamId(what: String, type: Class<*>, call: () -> Any?) {
        val before = session.requestCount
        val refused = assertThrows(IllegalArgumentException::class.java, { call() }, what)
        val message = refused.message!!
        assertTrue(message.startsWith("A " + type.typeName + " was given where the stream id is expected."), "$what: $message")
        assertTrue(message.contains("A stream is read by its UUID or its String key"), "$what: $message")
        assertTrue(message.contains("events.streamIdType("), "$what: $message")
        assertEquals(before, session.requestCount, "$what: nothing was sent")
    }

    // ------------------------------------------------------------ the stream read is the wrapped value's own

    @Test
    fun a_stream_named_by_a_declared_type_is_read_as_the_stream_of_the_value_it_wraps() {
        guidStore()
        val (id, _) = storedStreams()
        val plain = session.events.fetchStream(id)
        assertEquals(4, plain.size)
        val stamp = plain[1].timestamp()

        for (named in listOf<Any>(TripId(id), TripRef(id))) {
            val what = named.javaClass.simpleName
            assertEquals(ids(plain), ids(session.events.fetchStream(named)), what)
            assertEquals(ids(session.events.fetchStream(id, 2)), ids(session.events.fetchStream(named, 2)), what)
            assertEquals(2, session.events.fetchStream(named, 2).size, what)
            assertEquals(
                ids(session.events.fetchStream(id, 3, stamp, 2)), ids(session.events.fetchStream(named, 3, stamp, 2)), what,
            )
            assertEquals(ids(plain.drop(2)), ids(session.events.fetchStream(named, fromVersion = 3)), what)
            assertEquals(ids(session.events.fetchStream(id, timestamp = stamp)), ids(session.events.fetchStream(named, timestamp = stamp)), what)

            assertEquals(session.events.fetchStreamState(id), session.events.fetchStreamState(named), what)
            assertEquals(4L, session.events.fetchStreamState(named)!!.version(), what)

            val aggregate = session.events.aggregateStream(SimpleAggregate::class.java, named)!!
            assertEquals(id, aggregate.id, what)
            assertEquals(listOf(1, 2, 1), listOf(aggregate.aCount, aggregate.bCount, aggregate.cCount), what)
        }
    }

    @Test
    fun a_stream_that_is_not_stored_reads_as_it_does_by_the_plain_id() {
        guidStore()
        storedStreams()
        val nobody = TripId(UUID.randomUUID())

        assertTrue(session.events.fetchStream(nobody).isEmpty())
        assertNull(session.events.fetchStreamState(nobody))
        assertNull(session.events.aggregateStream(SimpleAggregate::class.java, nobody))
    }

    @Test
    fun the_same_for_a_store_whose_streams_are_named_by_a_string() {
        stringStore()
        val key = "trip/" + UUID.randomUUID()
        session.events.startStream(SimpleAggregateAsString::class.java, TripKey(key), AEvent(), BEvent(), CEvent())
        session.events.startStream(SimpleAggregateAsString::class.java, "trip/other", CEvent())
        session.saveChanges()
        val plain = session.events.fetchStream(key)
        assertEquals(3, plain.size)

        assertEquals(ids(plain), ids(session.events.fetchStream(TripKey(key))))
        assertEquals(ids(plain.take(2)), ids(session.events.fetchStream(TripKey(key), 2)))
        assertEquals(ids(plain.drop(1)), ids(session.events.fetchStream(TripKey(key), 0, null, 2)))
        assertEquals(session.events.fetchStreamState(key), session.events.fetchStreamState(TripKey(key)))
        assertEquals(key, session.events.fetchStreamState(TripKey(key))!!.key())
        assertEquals(key, session.events.aggregateStream(SimpleAggregateAsString::class.java, TripKey(key))!!.id)
    }

    @Test
    fun a_query_session_reads_by_a_declared_type_too() {
        guidStore()
        val (id, _) = storedStreams()

        store.querySession().use { query ->
            assertEquals(4, query.events.fetchStream(TripId(id)).size)
            assertEquals(4L, query.events.fetchStreamState(TripRef(id))!!.version())
            assertNotNull(query.events.aggregateStream(SimpleAggregate::class.java, TripId(id)))
        }
    }

    // ------------------------------------------------------------ in a batch and as a plan

    @Test
    fun a_batch_reads_by_a_declared_type() {
        guidStore()
        val (id, other) = storedStreams()

        val batch = session.createBatchQuery()
        val whole = batch.events.fetchStream(TripId(id))
        val upTo = batch.events.fetchStream(TripRef(id), 2)
        val bounded = batch.events.fetchStream(TripId(id), 0, null, 4)
        val state = batch.events.fetchStreamState(TripId(id))
        val others = batch.events.fetchStreamState(TripRef(other))
        val nobody = batch.events.fetchStreamState(TripId(UUID.randomUUID()))
        WireCounter().use { wire ->
            batch.execute()
            assertEquals(1, wire.roundTrips(), wire.messages().joinToString("\n"))
        }

        assertEquals(ids(session.events.fetchStream(id)), ids(whole.get()))
        assertEquals(2, upTo.get().size)
        assertEquals(listOf(4L), bounded.get().map { it.version() })
        assertEquals(4L, state.get()!!.version())
        assertEquals(1L, others.get()!!.version())
        assertNull(nobody.get())
    }

    @Test
    fun the_stream_query_plans_take_a_declared_type_alone_and_in_a_batch() {
        guidStore()
        val (id, _) = storedStreams()

        assertEquals(4L, session.queryByPlan(FetchStreamStatePlan(TripId(id)))!!.version())
        assertEquals(4, session.queryByPlan(FetchStreamPlan(TripRef(id))).size)
        assertEquals(2, session.queryByPlan(FetchStreamPlan(TripId(id), 2)).size)
        assertEquals(listOf(3L, 4L), session.queryByPlan(FetchStreamPlan(TripId(id), 0, null, 3)).map { it.version() })

        val batch = session.createBatchQuery()
        val state = batch.queryByPlan(FetchStreamStatePlan(TripRef(id)))
        val events = batch.queryByPlan(FetchStreamPlan(TripId(id), 3))
        batch.execute()
        assertEquals(4L, state.get()!!.version())
        assertEquals(3, events.get().size)
    }

    @Test
    fun the_plans_of_a_string_store_take_its_declared_type() {
        stringStore()
        val key = "trip/" + UUID.randomUUID()
        session.events.startStream(SimpleAggregateAsString::class.java, key, AEvent(), BEvent())
        session.saveChanges()

        assertEquals(2L, session.queryByPlan(FetchStreamStatePlan(TripKey(key)))!!.version())
        val batch = session.createBatchQuery()
        val events = batch.queryByPlan(FetchStreamPlan(TripKey(key)))
        val state = batch.events.fetchStreamState(TripKey(key))
        batch.execute()
        assertEquals(2, events.get().size)
        assertEquals(key, state.get()!!.key())
    }

    // ------------------------------------------------------------ one round trip, as by the plain id

    @Test
    fun a_read_by_a_declared_type_is_the_one_round_trip_of_the_read_by_its_value() {
        guidStore()
        val (id, _) = storedStreams()

        fun oneRoundTrip(what: String, work: () -> Unit) {
            WireCounter().use { wire ->
                work()
                assertEquals(1, wire.roundTrips(), what + ":\n" + wire.messages().joinToString("\n"))
            }
        }
        oneRoundTrip("a stream") { session.events.fetchStream(TripId(id)) }
        oneRoundTrip("a stream within every bound") { session.events.fetchStream(TripRef(id), 3, Instant.now(), 2) }
        oneRoundTrip("a stream's state") { session.events.fetchStreamState(TripId(id)) }
        oneRoundTrip("a live aggregate") { session.events.aggregateStream(SimpleAggregate::class.java, TripRef(id)) }
        oneRoundTrip("a plan") { session.queryByPlan(FetchStreamPlan(TripId(id))) }
    }

    // ------------------------------------------------------------ a plain id held as a wider type

    @Test
    fun a_plain_id_held_as_any_is_taken() {
        guidStore()
        val (id, _) = storedStreams()
        val held: Any = id

        assertEquals(4, session.events.fetchStream(held).size)
        assertEquals(2, session.events.fetchStream(held, 2).size)
        assertEquals(4L, session.events.fetchStreamState(held)!!.version())
        assertEquals(id, session.events.aggregateStream(SimpleAggregate::class.java, held)!!.id)
    }

    // ------------------------------------------------------------ the guards of the value apply to its wrapper

    @Test
    fun a_wrapper_gets_the_answers_of_the_value_it_wraps() {
        guidStore()
        storedStreams()

        val nothing = assertThrows(IllegalArgumentException::class.java) { session.events.fetchStream(LooseTripId(null)) }
        assertTrue(nothing.message!!.endsWith("LooseTripId given as the stream id wraps null"), nothing.message)
        assertThrows(IllegalArgumentException::class.java) { session.events.fetchStreamState(LooseTripId(null)) }

        // a key held as any, on a store of Guid ids: what the call that takes a key answers
        val key: Any = "a-key"
        assertThrows(IllegalStateException::class.java) { session.events.fetchStream(key) }
        assertThrows(IllegalStateException::class.java) { session.events.aggregateStream(SimpleAggregate::class.java, key) }
        // Marten 10.7.0 answers null for a key's state on a store of Guid ids (JasperFx/marten#6462), and so does this
        assertNull(session.events.fetchStreamState(key))
    }

    @Test
    fun a_guid_held_as_any_on_a_string_store_is_refused_as_the_call_that_takes_a_guid() {
        stringStore()
        val id: Any = UUID.randomUUID()

        assertThrows(IllegalStateException::class.java) { session.events.fetchStream(id) }
        assertThrows(IllegalStateException::class.java) { session.events.fetchStreamState(id) }
        assertThrows(IllegalStateException::class.java) { session.events.aggregateStream(SimpleAggregateAsString::class.java, id) }
    }

    // ------------------------------------------------------------ anything else where the id is expected

    /**
     * Each of these compiles, in Kotlin and in Java, only because a stream id of any type is taken; against the
     * `UUID` and `String` forms alone each is a compile error. Each is refused before anything is sent.
     */
    @Test
    fun a_value_that_is_no_stream_id_is_refused_at_the_call_and_nothing_is_sent() {
        guidStore()
        val (id, _) = storedStreams()
        val events = session.events

        assertNotAStreamId("fetchStream(an event shaped like an id)", TripShipped::class.java) { events.fetchStream(TripShipped(id)) }
        assertNotAStreamId("fetchStream(an event, 2)", TripShipped::class.java) { events.fetchStream(TripShipped(id), 2) }
        assertNotAStreamId("fetchStreamState(an event)", TripShipped::class.java) { events.fetchStreamState(TripShipped(id)) }
        assertNotAStreamId("fetchStream(a value class event)", TripRenamed::class.java) { events.fetchStream(TripRenamed("north")) }
        assertNotAStreamId("fetchStream(a number)", Integer::class.java) { events.fetchStream(2) }
        assertNotAStreamId("fetchStream(a number, 3)", Integer::class.java) { events.fetchStream(2, 3) }
        assertNotAStreamId("fetchStreamState(a number)", Integer::class.java) { events.fetchStreamState(2) }
        assertNotAStreamId("aggregateStream(type, a number)", Integer::class.java) { events.aggregateStream(SimpleAggregate::class.java, 2) }
        assertNotAStreamId("fetchStream(a time)", Instant::class.java) { events.fetchStream(Instant.now()) }
        assertNotAStreamId("fetchStream(a list of ids)", listOf(id).javaClass) { events.fetchStream(listOf(id)) }
        assertNotAStreamId("fetchStream(an optional id)", Optional::class.java) { events.fetchStream(Optional.of(id)) }
        assertNotAStreamId("aggregateStream(type, an aggregate)", SimpleAggregate::class.java) {
            events.aggregateStream(SimpleAggregate::class.java, SimpleAggregate())
        }
        assertNotAStreamId("fetchStream(a StringBuilder)", StringBuilder::class.java) { events.fetchStream(StringBuilder("a-key")) }
    }

    @Test
    fun the_same_refusal_in_a_batch_is_at_the_call_and_a_plans_where_it_is_run() {
        guidStore()
        val (id, _) = storedStreams()

        val batch = session.createBatchQuery()
        assertNotAStreamId("batch fetchStream(an event)", TripShipped::class.java) { batch.events.fetchStream(TripShipped(id)) }
        assertNotAStreamId("batch fetchStream(a number, 2)", Integer::class.java) { batch.events.fetchStream(2, 2) }
        assertNotAStreamId("batch fetchStreamState(a list)", listOf(id).javaClass) { batch.events.fetchStreamState(listOf(id)) }
        // the batch is still usable: the refused calls enlisted nothing
        val state = batch.events.fetchStreamState(TripId(id))
        batch.execute()
        assertEquals(4L, state.get()!!.version())

        // a plan holds no store, so it is built with anything and refused where it is run
        val plan = FetchStreamPlan(TripShipped(id))
        assertNotAStreamId("a plan run alone", TripShipped::class.java) { session.queryByPlan(plan) }
        val second = session.createBatchQuery()
        assertNotAStreamId("a plan in a batch", TripShipped::class.java) { second.queryByPlan(plan) }
        assertNotAStreamId("a state plan", Integer::class.java) { session.queryByPlan(FetchStreamStatePlan(2)) }
    }

    /** The message names the argument's type and never what it holds. */
    @Test
    fun the_refusal_never_holds_the_value() {
        guidStore()
        val secret = UUID.randomUUID()

        val refused = assertThrows(IllegalArgumentException::class.java) { session.events.fetchStream(TripShipped(secret)) }

        assertFalse(refused.message!!.contains(secret.toString()), refused.message)
        assertTrue(refused.message!!.contains(TripShipped::class.java.typeName), refused.message)
    }

    /** A type that wraps a `UUID` and was not declared is not a stream id, whatever its shape. */
    @Test
    fun a_type_nobody_declared_is_not_a_stream_id_in_a_store_with_no_declared_type() {
        storeOptions { }

        assertNotAStreamId("fetchStream(an undeclared wrapper)", TripId::class.java) { session.events.fetchStream(TripId(UUID.randomUUID())) }
        assertNotAStreamId("fetchStreamState(an undeclared wrapper)", TripId::class.java) { session.events.fetchStreamState(TripId(UUID.randomUUID())) }
    }
}
