package net.jasperfx.marten.events

import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.test.OneOffConfigurationsContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** A stream id of the application's own: a class wrapping the Guid. */
data class TripId(val value: UUID)

/** The same as a Kotlin value class, which is boxed where a stream id of any type is taken. */
@JvmInline
value class TripRef(val value: UUID)

/** A stream key of the application's own. */
data class TripKey(val value: String)

/** A stream id type that can hold nothing. */
class LooseTripId(val value: UUID?)

/** An event shaped like a stream id type: one `UUID` member and nothing else. */
data class TripShipped(val tripId: UUID)

/** An event that is a value class over a text. */
@JvmInline
value class TripRenamed(val name: String)

/** Not a stream id type: it wraps two values. */
data class TwoPartTripId(val region: UUID, val trip: UUID)

/** Not a stream id type of an event store: it wraps a number. */
data class TripNumber(val value: Int)

/**
 * Stream ids of the application's own types (#43), in the schema `events_wrapped_stream_ids`: `startStream`,
 * `append` and the appends that name a version or a lock take a value of a type declared with
 * `events.streamIdType(...)`, and write the value it wraps. The JVM's own; Marten's strong-typed ids are the model.
 *
 * **Only a declared type is taken.** A stream id parameter of any type lets a call that leaves the id out compile,
 * in Kotlin and in Java, with its first event where the id is expected (measured: the shapes below are the rows of
 * that table); under the document id rule alone an event with one `UUID` member would then be read as the id and
 * the rest written to the stream it names. Each such call is refused here, with nothing queued.
 */
class WrappedStreamIdTests : OneOffConfigurationsContext("events_wrapped_stream_ids") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun guidStore() = storeOptions { options ->
        options.events { it.streamIdType(TripId::class.java).streamIdType(TripRef::class.java).streamIdType(LooseTripId::class.java) }
    }

    private fun stringStore() = storeOptions { options ->
        options.events { it.streamIdentity(StreamIdentity.AS_STRING).streamIdType(TripKey::class.java) }
    }

    private fun assertNothingQueued() {
        assertTrue(session.pendingChanges.streams().isEmpty())
        assertFalse(session.pendingChanges.hasOutstandingWork())
    }

    private fun assertIdMissing(what: String, type: Class<*>, call: () -> Any?) {
        val refused = assertThrows(IllegalArgumentException::class.java, { call() }, what)
        val message = refused.message!!
        assertTrue(message.startsWith("A " + type.typeName + " was given where the stream id is expected."), "$what: $message")
        assertTrue(message.contains("The stream id is probably missing from this call"), "$what: $message")
        assertTrue(message.contains("events.streamIdType("), "$what: $message")
        assertNothingQueued()
    }

    // ------------------------------------------------------------ the stored id is the wrapped value's own

    /** The rows of a stream started and appended to through a wrapper are the rows of the same calls with its value. */
    @Test
    fun a_stream_named_by_a_declared_type_is_stored_under_the_value_it_wraps() {
        guidStore()
        val wrapped = UUID.randomUUID()
        val plain = UUID.randomUUID()

        session.events.startStream(SimpleAggregate::class.java, TripId(wrapped), AEvent(), BEvent())
        session.events.startStream(SimpleAggregate::class.java, plain, AEvent(), BEvent())
        session.saveChanges()
        session.events.append(TripId(wrapped), CEvent())
        session.events.append(plain, CEvent())
        session.saveChanges()

        val streamColumns = "type, version, tenant_id, is_archived"
        assertEquals(rows.select(streamColumns, "mt_streams", "where id = ?", plain), rows.select(streamColumns, "mt_streams", "where id = ?", wrapped))
        val eventColumns = "version, type, mt_dotnet_type, tenant_id, data::text, is_archived"
        val theirs = rows.select(eventColumns, "mt_events", "where stream_id = ? order by version", plain)
        assertEquals(3, theirs.size)
        assertEquals(theirs, rows.select(eventColumns, "mt_events", "where stream_id = ? order by version", wrapped))
        assertEquals(2L, rows.count("mt_streams"), "no other stream was written")
    }

    @Test
    fun every_call_that_writes_takes_a_declared_type_with_the_events_one_by_one_or_as_a_collection() {
        guidStore()
        val ids = List(6) { UUID.randomUUID() }

        val started: StreamAction = session.events.startStream(TripId(ids[0]), AEvent())
        assertEquals(ids[0], started.id())
        session.events.startStream(TripId(ids[1]), listOf(AEvent(), BEvent()))
        session.events.startStream(SimpleAggregate::class.java, TripRef(ids[2]), AEvent())
        session.events.startStream(SimpleAggregate::class.java, TripRef(ids[3]), listOf(AEvent(), BEvent()))
        session.events.append(TripId(ids[4]), AEvent())
        session.events.append(TripRef(ids[5]), listOf(AEvent(), BEvent()))
        session.saveChanges()
        assertEquals(listOf(1L, 2L, 1L, 2L, 1L, 2L), ids.map { rows.streamVersion(it) })

        assertEquals(1L, session.events.appendExpectingVersion(TripId(ids[0]), 2, BEvent()).expectedVersionOnServer())
        assertEquals(2L, session.events.appendExpectingVersion(TripRef(ids[1]), 4, listOf(CEvent(), CEvent())).expectedVersionOnServer())
        assertEquals(1L, session.events.appendOptimistic(TripId(ids[2]), BEvent()).expectedVersionOnServer())
        assertEquals(2L, session.events.appendOptimistic(TripRef(ids[3]), listOf(CEvent())).expectedVersionOnServer())
        session.saveChanges()
        assertEquals(1L, session.events.appendExclusive(TripId(ids[4]), BEvent()).expectedVersionOnServer())
        session.saveChanges()
        assertEquals(2L, session.events.appendExclusive(TripRef(ids[5]), listOf(CEvent())).expectedVersionOnServer())
        session.saveChanges()

        assertEquals(listOf(2L, 4L, 2L, 3L, 2L, 3L), ids.map { rows.streamVersion(it) })
        assertEquals(6L, rows.count("mt_streams"))
    }

    @Test
    fun the_same_for_a_store_whose_streams_are_named_by_a_string() {
        stringStore()
        val key = "trip/" + UUID.randomUUID()

        assertEquals(key, session.events.startStream(SimpleAggregateAsString::class.java, TripKey(key), AEvent()).key())
        session.saveChanges()
        session.events.append(TripKey(key), BEvent())
        session.events.appendExpectingVersion(TripKey(key), 3, CEvent())
        session.saveChanges()
        session.events.appendOptimistic(TripKey(key), AEvent())
        session.saveChanges()
        session.events.appendExclusive(TripKey(key), listOf(AEvent()))
        session.saveChanges()

        assertEquals(5L, rows.streamVersion(key))
        assertEquals(1L, rows.count("mt_streams"))
    }

    /** A `UUID` or a `String` in a variable of a wider type is what it is. */
    @Test
    fun a_plain_id_held_as_any_is_taken() {
        guidStore()
        val id: Any = UUID.randomUUID()

        session.events.startStream(id, AEvent())
        session.events.append(id, BEvent())
        session.saveChanges()

        assertEquals(2L, rows.streamVersion(id))
    }

    // ------------------------------------------------------------ the guards of the value apply to its wrapper

    @Test
    fun a_wrapper_gets_the_refusals_of_the_value_it_wraps() {
        guidStore()
        val empty = UUID(0L, 0L)

        val refused = assertThrows(IllegalArgumentException::class.java) { session.events.startStream(TripId(empty), AEvent()) }
        assertEquals("Cannot use an empty UUID as the stream id", refused.message)
        assertThrows(IllegalArgumentException::class.java) { session.events.append(TripRef(empty), AEvent()) }

        val nothing = assertThrows(IllegalArgumentException::class.java) { session.events.append(LooseTripId(null), AEvent()) }
        assertTrue(nothing.message!!.endsWith("LooseTripId given as the stream id wraps null"), nothing.message)

        // a key held as any, on a store with Guid ids: the refusal of the call that takes a key
        val key: Any = "a-key"
        assertThrows(IllegalStateException::class.java) { session.events.append(key, AEvent()) }
        assertNothingQueued()
    }

    // ------------------------------------------------------------ the stream id left out of the call

    /** Each of these compiles. Without the declaration rule the first event would be read as the stream id. */
    @Test
    fun a_call_that_leaves_the_stream_id_out_is_refused_and_queues_nothing() {
        guidStore()
        val events = session.events

        assertIdMissing("append(event, event)", AEvent::class.java) { events.append(AEvent(), BEvent()) }
        assertIdMissing("append(event)", AEvent::class.java) { events.append(AEvent()) }
        assertIdMissing("append(event shaped like an id, event)", TripShipped::class.java) { events.append(TripShipped(UUID.randomUUID()), BEvent()) }
        assertIdMissing("append(value class event, event)", TripRenamed::class.java) { events.append(TripRenamed("north"), BEvent()) }
        assertIdMissing("append(collection)", listOf(AEvent()).javaClass) { events.append(listOf(AEvent())) }
        assertIdMissing("startStream(type, event)", AEvent::class.java) { events.startStream(SimpleAggregate::class.java, AEvent()) }
        assertIdMissing("startStream(type, event, event)", AEvent::class.java) { events.startStream(SimpleAggregate::class.java, AEvent(), BEvent()) }
        assertIdMissing("startStream(event, event)", AEvent::class.java) { events.startStream(AEvent(), BEvent()) }
        assertIdMissing("append(a StringBuilder, event)", StringBuilder::class.java) { events.append(StringBuilder("a-key"), AEvent()) }
        assertIdMissing("appendOptimistic(event, event)", AEvent::class.java) { events.appendOptimistic(AEvent(), BEvent()) }
        assertIdMissing("appendExclusive(event, event)", AEvent::class.java) { events.appendExclusive(AEvent(), BEvent()) }
        assertIdMissing("appendExpectingVersion(event, 2, event)", AEvent::class.java) { events.appendExpectingVersion(AEvent(), 2, BEvent()) }

        session.saveChanges()
        store.storage.ensureEventStorageExists()
        assertEquals(0L, rows.count("mt_streams"))
        assertEquals(0L, rows.count("mt_events"))
    }

    /** The message names the argument's type and never what it holds. */
    @Test
    fun the_refusal_never_holds_the_value() {
        guidStore()
        val secret = UUID.randomUUID()

        val refused = assertThrows(IllegalArgumentException::class.java) { session.events.append(TripShipped(secret), BEvent()) }

        assertFalse(refused.message!!.contains(secret.toString()), refused.message)
        assertTrue(refused.message!!.contains(TripShipped::class.java.typeName), refused.message)
    }

    /** A type that wraps a `UUID` and was not declared is not a stream id, whatever its shape. */
    @Test
    fun a_type_nobody_declared_is_not_a_stream_id_in_a_store_with_no_declared_type() {
        storeOptions { }

        assertIdMissing("append(an undeclared wrapper, event)", TripId::class.java) { session.events.append(TripId(UUID.randomUUID()), AEvent()) }
    }

    /** The other way round: a declared stream id type among the events is the id in the wrong place. */
    @Test
    fun a_value_of_a_declared_type_handed_over_as_an_event_is_refused() {
        guidStore()
        val streamId = UUID.randomUUID()

        val refused = assertThrows(IllegalArgumentException::class.java) { session.events.append(streamId, TripId(streamId)) }
        assertTrue(refused.message!!.contains("cannot be appended as an event: it is a stream id type of this store"), refused.message)
        assertThrows(IllegalArgumentException::class.java) { session.events.startStream(streamId, AEvent(), TripRef(streamId)) }
        assertThrows(IllegalArgumentException::class.java) { session.events.append(TripId(streamId), listOf(TripId(streamId))) }
        assertNothingQueued()
    }

    // ------------------------------------------------------------ checked when the store is built

    private fun assertRefusedAtBuild(fragment: String, identity: StreamIdentity, vararg types: Class<*>, eventType: Class<*>? = null) {
        val refused = assertThrows(IllegalArgumentException::class.java) {
            storeOptions { options ->
                options.events { events ->
                    events.streamIdentity(identity)
                    types.forEach { events.streamIdType(it) }
                    if (eventType != null) events.addEventType(eventType)
                }
            }
        }
        assertTrue(refused.message!!.contains(fragment), refused.message)
        assertTrue(refused.message!!.contains(types.last().name), refused.message)
    }

    @Test
    fun a_declared_type_that_cannot_name_the_stores_streams_is_refused_when_the_store_is_built() {
        // the other kind of stream identity, with the setting named as the call's own refusal names it
        assertRefusedAtBuild("names its streams by a UUID (events.streamIdentity = AS_GUID)", StreamIdentity.AS_GUID, TripKey::class.java)
        assertRefusedAtBuild("names its streams by a string (events.streamIdentity = AS_STRING)", StreamIdentity.AS_STRING, TripId::class.java)
        // no wrapper of one value
        assertRefusedAtBuild("wraps exactly one UUID or one String", StreamIdentity.AS_GUID, TwoPartTripId::class.java)
        assertRefusedAtBuild("wraps exactly one UUID or one String", StreamIdentity.AS_GUID, UUID::class.java)
        assertRefusedAtBuild("wraps exactly one UUID or one String", StreamIdentity.AS_STRING, String::class.java)
        // a wrapper of a value no stream is named by
        assertRefusedAtBuild("what it wraps is a integer column's value", StreamIdentity.AS_GUID, TripNumber::class.java)
    }

    @Test
    fun a_declared_type_that_is_also_an_event_type_is_refused_when_the_store_is_built() {
        assertRefusedAtBuild("registered as an event type", StreamIdentity.AS_GUID, TripId::class.java, eventType = TripId::class.java)
    }

    @Test
    fun the_declared_types_are_the_stores_options_and_survive_a_copy() {
        val store = guidStore()

        val declared = listOf(TripId::class.java, TripRef::class.java, LooseTripId::class.java)
        assertEquals(declared, store.options.events.streamIdTypes)
        assertEquals(declared, store.options.toBuilder().build().events.streamIdTypes)
        assertTrue(storeOptions { }.options.events.streamIdTypes.isEmpty(), "none unless declared")
    }
}
