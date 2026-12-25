package net.jasperfx.marten.events

import net.jasperfx.events.ArchivedStreamException
import net.jasperfx.events.EventDeserializationFailureException
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.ExistingStreamIdCollisionException
import net.jasperfx.events.StreamActionType
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.UnknownEventTypeException
import net.jasperfx.events.daemon.ShardFailureCategory
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.test.OneOffConfigurationsContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/** Marten's `Bug1019.Product`: an event that is no part of any aggregate. */
class ReadFailureProduct(var id: Int = 0, var name: String = "", var price: Int = 0)

/**
 * The guards on a stream's identity and what a session says of its pending streams (#43), in the schema
 * `events_stream_guards`. Marten 10.7.0's tests by name:
 *
 * - `CoreTests/Exceptions/stream_identity_mismatch_message` (marten#5474): the two messages name the setting that
 *   decides the identity and the calls to use. Marten reads two constants; the JVM's are raised by a call.
 * - `EventSourcingTests/marking_stream_as_isnew_on_capture`.
 * - `DocumentDbTests/SessionMechanics/ejecting_all_pending_changes.will_clear_all_event_operations`.
 * - `EventSourcingTests/empty_stream_identity_is_not_a_wildcard.fetching_the_empty_guid_reads_only_that_stream`
 *   (marten#6283); the facts of that class that the shared compliance suite carries are in
 *   `StreamIdentityGuardCompliance`, and its batched, compacting and fetch-for-writing facts are other nodes'.
 */
class StreamIdentityGuardTests : OneOffConfigurationsContext("events_stream_guards") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    // =========== Marten: stream_identity_mismatch_message

    @Test
    fun guid_message_names_the_setting_and_the_overloads() {
        val refused = assertThrows(IllegalStateException::class.java) { session.events.append("a-key", AEvent()) }

        val message = refused.message!!
        assertTrue(message.contains("AS_GUID"), message)
        assertTrue(message.contains("events.streamIdentity"), message)
        assertTrue(message.contains("the calls that take a UUID stream id"), message)
        assertTrue(message.contains("AS_STRING"), message)
    }

    @Test
    fun string_message_names_the_setting_and_the_overloads() {
        val store = storeOptions { options -> options.events { it.streamIdentity(StreamIdentity.AS_STRING) } }

        val refused = store.lightweightSession().use { session ->
            assertThrows(IllegalStateException::class.java) { session.events.append(UUID.randomUUID(), AEvent()) }
        }

        val message = refused.message!!
        assertTrue(message.contains("AS_STRING"), message)
        assertTrue(message.contains("events.streamIdentity"), message)
        assertTrue(message.contains("the calls that take a stream key"), message)
        assertTrue(message.contains("AS_GUID"), message)
    }

    /** The JVM's own: every call that names a stream is behind the same guard, and a refused call queues nothing. */
    @Test
    fun every_call_that_names_a_stream_of_the_other_identity_is_refused() {
        val key = "a-key"
        assertThrows(IllegalStateException::class.java) { session.events.startStream(key, AEvent()) }
        assertThrows(IllegalStateException::class.java) { session.events.startStream(SimpleAggregateAsString::class.java, key, AEvent()) }
        assertThrows(IllegalStateException::class.java) { session.events.append(key, listOf(AEvent())) }
        assertThrows(IllegalStateException::class.java) { session.events.appendExpectingVersion(key, 1, AEvent()) }
        assertThrows(IllegalStateException::class.java) { session.events.appendOptimistic(key, AEvent()) }
        assertThrows(IllegalStateException::class.java) { session.events.appendExclusive(key, AEvent()) }
        assertThrows(IllegalStateException::class.java) { session.events.fetchStream(key) }
        assertThrows(IllegalStateException::class.java) { session.events.aggregateStream(SimpleAggregateAsString::class.java, key) }
        assertThrows(IllegalStateException::class.java) { session.events.fetchForWriting(SimpleAggregateAsString::class.java, key) }
        assertTrue(session.pendingChanges.streams().isEmpty())
    }

    // =========== Marten: marking_stream_as_isnew_on_capture

    @Test
    fun isnew_on_start_stream() {
        session.events.startNewStream(SimpleAggregate::class.java, AEvent(), BEvent())

        assertEquals(StreamActionType.START, session.pendingChanges.streams().single().actionType())
    }

    @Test
    fun isnew_on_start_stream_2() {
        session.events.startStream(SimpleAggregate::class.java, UUID.randomUUID(), AEvent(), BEvent())

        assertEquals(StreamActionType.START, session.pendingChanges.streams().single().actionType())
    }

    @Test
    fun should_be_existing_stream_on_append_event() {
        session.events.append(UUID.randomUUID(), AEvent(), BEvent())

        assertEquals(StreamActionType.APPEND, session.pendingChanges.streams().single().actionType())
    }

    // =========== Marten: ejecting_all_pending_changes

    @Test
    fun will_clear_all_event_operations() {
        session.events.startStream(UUID.randomUUID(), AEvent(), BEvent())
        session.events.append(UUID.randomUUID(), CEvent())
        assertTrue(session.pendingChanges.streams().isNotEmpty())

        session.ejectAllPendingChanges()

        assertTrue(session.pendingChanges.streams().isEmpty())
        session.saveChanges()
        store.storage.ensureEventStorageExists()
        assertEquals(0L, rows.count("mt_streams"), "what was ejected is not written by the next save")
    }

    // =========== Marten: empty_stream_identity_is_not_a_wildcard

    /**
     * A stream that really is named by the empty id (Marten seeds one through its bulk insert; here two rows are
     * moved to it underneath the store): a read of the empty id reads that stream and no other.
     */
    @Test
    fun fetching_the_empty_guid_reads_only_that_stream() {
        val empty = UUID(0L, 0L)
        val moved = UUID.randomUUID()
        val other = UUID.randomUUID()
        session.events.startStream(moved, AEvent(), BEvent())
        session.events.startStream(other, AEvent(), BEvent(), CEvent())
        session.saveChanges()
        // the events refer to their stream's row, so the row of the empty id comes first
        assertEquals(1, rows.insertSelect("mt_streams", "id, type, version, timestamp, tenant_id", "?, type, version, timestamp, tenant_id", "where id = ?", empty, moved))
        assertEquals(2, rows.update("mt_events", "stream_id = ?", "where stream_id = ?", empty, moved))

        store.querySession().use { query ->
            assertEquals(listOf("a_event", "b_event"), query.events.fetchStream(empty).map { it.eventTypeName() })
            assertEquals(3, query.events.fetchStream(other).size)
        }
    }

    /** The JVM's own: with no such stream the empty id and the empty key read nothing, and are refused on a write. */
    @Test
    fun the_empty_id_names_no_stream() {
        val empty = UUID(0L, 0L)
        session.events.startStream(UUID.randomUUID(), AEvent(), BEvent())
        session.saveChanges()

        store.querySession().use { query ->
            assertTrue(query.events.fetchStream(empty).isEmpty())
            assertNull(query.events.aggregateStream(SimpleAggregate::class.java, empty))
        }
        for (call in listOf<() -> Unit>(
            { session.events.startStream(empty, AEvent()) },
            { session.events.startStream(SimpleAggregate::class.java, empty, listOf(AEvent())) },
            { session.events.append(empty, AEvent()) },
            { session.events.appendExpectingVersion(empty, 1, AEvent()) },
            { session.events.appendOptimistic(empty, AEvent()) },
            { session.events.appendExclusive(empty, AEvent()) },
        )) {
            val refused = assertThrows(IllegalArgumentException::class.java) { call() }
            assertEquals("Cannot use an empty UUID as the stream id", refused.message)
        }
        assertTrue(session.pendingChanges.streams().isEmpty())
    }
}

/**
 * What a read does with a row it cannot make an event of (#43), in the schema `events_read_failures`: a type no
 * class is found for is `UnknownEventTypeException`, a body that cannot be read as its type is
 * `EventDeserializationFailureException`, each naming the row's sequence and declaring its own category. Marten
 * 10.7.0's `Bug_1019_event_type_not_found_bad_exception_message.unknown_type_should_report_type_name` by name; the
 * rest are the JVM's own (Marten's are `EventFailureContextTests`, in `jasperfx`, and the compliance facts).
 */
class EventReadFailureTests : OneOffConfigurationsContext("events_read_failures") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun storedStream(store: DocumentStore = this.store): UUID {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(streamId, ReadFailureProduct(1, "prod1", 108), AEvent())
            session.saveChanges()
        }
        return streamId
    }

    private fun sequenceOf(streamId: UUID, version: Long): Long =
        rows.select("seq_id", "mt_events", "where stream_id = ? and version = ?", streamId, version)[0][0] as Long

    // Marten: Bug_1019_event_type_not_found_bad_exception_message
    @Test
    fun unknown_type_should_report_type_name() {
        val streamId = storedStream()
        val newTypeName = "Foo, Bar"
        assertEquals(1, rows.update("mt_events", "mt_dotnet_type = ?, type = ?", "where stream_id = ? and version = 1", newTypeName, "foo", streamId))

        val ex = assertThrows(UnknownEventTypeException::class.java) { store.querySession().use { it.events.fetchStream(streamId) } }

        assertTrue(ex.message!!.contains(newTypeName), ex.message)
        assertTrue(ex.message!!.contains("'foo'"), ex.message)
        assertEquals("foo", ex.eventTypeName())
        assertEquals(sequenceOf(streamId, 1), ex.sequence())
        assertEquals(ShardFailureCategory.UNKNOWN_EVENT_TYPE, ex.category())
    }

    /** A row with no stored class name, as the command pipeline writes one and as another runtime may. */
    @Test
    fun an_unknown_type_with_no_stored_class_name_is_named_by_its_alias_alone() {
        val streamId = storedStream()
        assertEquals(1, rows.update("mt_events", "mt_dotnet_type = null, type = ?", "where stream_id = ? and version = 2", "written_elsewhere", streamId))

        val ex = assertThrows(UnknownEventTypeException::class.java) { store.querySession().use { it.events.fetchStream(streamId) } }

        assertTrue(ex.message!!.startsWith("Unknown event type name 'written_elsewhere'. "), ex.message)
        assertEquals(sequenceOf(streamId, 2), ex.sequence())
    }

    @Test
    fun a_body_that_cannot_be_read_as_its_type_is_a_deserialization_failure_that_names_the_row() {
        val streamId = storedStream()
        assertEquals(1, rows.update("mt_events", "data = '\"unreadable\"'::jsonb", "where stream_id = ? and version = 1", streamId))

        val ex = assertThrows(EventDeserializationFailureException::class.java) { store.querySession().use { it.events.fetchStream(streamId) } }

        val sequence = sequenceOf(streamId, 1)
        assertEquals("Event deserialization error on sequence = " + sequence + " for event type read_failure_product", ex.message)
        assertEquals(sequence, ex.sequence())
        assertEquals("read_failure_product", ex.eventTypeName())
        assertEquals(ShardFailureCategory.EVENT_SERIALIZATION, ex.category())
        assertEquals(streamId, ex.streamId())
        assertNull(ex.streamKey())
        assertEquals("*DEFAULT*", ex.tenantId())
        assertNotNull(ex.cause)
        assertFalse(ex.message!!.contains("unreadable"), "the message never holds the body")
    }

    @Test
    fun the_same_for_a_string_key_and_through_a_live_aggregation_and_a_fetch_for_writing() {
        val store = storeOptions { options -> options.events { it.streamIdentity(StreamIdentity.AS_STRING) } }
        val key = "trip-" + UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregateAsString::class.java, key, AEvent(), BEvent())
            session.saveChanges()
        }
        assertEquals(1, rows.update("mt_events", "data = '[1, 2]'::jsonb", "where stream_id = ? and version = 2", key))

        val read = assertThrows(EventDeserializationFailureException::class.java) { store.querySession().use { it.events.fetchStream(key) } }
        assertEquals(key, read.streamKey())
        assertNull(read.streamId())
        assertThrows(EventDeserializationFailureException::class.java) {
            store.querySession().use { it.events.aggregateStream(SimpleAggregateAsString::class.java, key) }
        }
        assertThrows(EventDeserializationFailureException::class.java) {
            store.lightweightSession().use { it.events.fetchForWriting(SimpleAggregateAsString::class.java, key) }
        }
    }
}

/**
 * An append to an archived stream (#43), in the schema `events_archived_append`: the append function's own refusal
 * (`MT001`) is `ArchivedStreamException`, as Marten's `QuickAppendEventsOperationBase.TryTransform` makes it, and
 * the save writes nothing. Archiving itself is a later node's: the stream is marked underneath the store.
 */
class AppendToArchivedStreamTests : OneOffConfigurationsContext("events_archived_append") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun archived(store: DocumentStore, stream: Any) {
        store.lightweightSession().use { session ->
            if (stream is UUID) session.events.startStream(SimpleAggregate::class.java, stream, AEvent(), BEvent())
            else session.events.startStream(SimpleAggregateAsString::class.java, stream as String, AEvent(), BEvent())
            session.saveChanges()
        }
        assertEquals(1, rows.update("mt_streams", "is_archived = true", "where id = ?", stream))
        assertEquals(2, rows.update("mt_events", "is_archived = true", "where stream_id = ?", stream))
    }

    private fun appendIsRefused(identity: StreamIdentity) {
        val store = storeOptions { options -> options.events { it.streamIdentity(identity) } }
        val stream: Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else "order-" + UUID.randomUUID()
        archived(store, stream)
        val other = UUID.randomUUID()

        store.lightweightSession().use { session ->
            if (stream is UUID) session.events.append(stream, CEvent()) else session.events.append(stream as String, CEvent())
            if (stream is UUID) session.events.startStream(other, AEvent()) else session.events.startStream(other.toString(), AEvent())

            val refused = assertThrows(ArchivedStreamException::class.java) { session.saveChanges() }

            assertEquals(stream, refused.id())
            assertTrue(refused.message!!.contains("is archived and cannot be appended to"), refused.message)
            assertTrue(refused.message!!.contains(stream.toString()), refused.message)
            assertNotNull(refused.cause)
            assertEquals(2, session.pendingChanges.streams().size, "a refused save keeps the session's streams")
        }
        assertEquals(2L, rows.streamVersion(stream))
        assertEquals(2L, rows.count("mt_events"))
        assertNull(rows.streamRow(if (stream is UUID) other else other.toString()), "the other stream of the save is not written either")
    }

    @Test
    fun an_append_to_an_archived_stream_is_refused_and_nothing_is_written() = appendIsRefused(StreamIdentity.AS_GUID)

    @Test
    fun an_append_to_an_archived_stream_is_refused_and_nothing_is_written_with_string_identity() = appendIsRefused(StreamIdentity.AS_STRING)

    /**
     * The function checks the version it was given before it looks at the archive (Marten's function, the JVM's
     * too): an append that names the stream's version is refused as archived, one that names another version as a
     * version mismatch, and a start of the archived id as a collision, as for any stored stream.
     */
    @Test
    fun the_version_is_checked_before_the_archive() {
        val store = storeOptions { }
        val stream = UUID.randomUUID()
        archived(store, stream)

        store.lightweightSession().use { session ->
            session.events.appendExpectingVersion(stream, 3, CEvent())
            assertThrows(ArchivedStreamException::class.java) { session.saveChanges() }
        }
        store.lightweightSession().use { session ->
            session.events.appendExpectingVersion(stream, 5, CEvent())
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        }
        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, stream, AEvent())
            assertThrows(ExistingStreamIdCollisionException::class.java) { session.saveChanges() }
        }
        assertEquals(2L, rows.streamVersion(stream))
        assertEquals(2L, rows.count("mt_events"))
    }
}
