package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.NonExistentStreamException
import net.jasperfx.events.StreamAction
import net.jasperfx.events.StreamActionType
import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * A store that asks every new stream for its type (#43), in the schema `events_mandatory_stream_type`: Marten
 * 10.7.0's `mandatory_stream_type_behavior`, by name. Marten runs its theories once per append mode; here each
 * runs under the default mode and under `Quick` (a leaf class each), for Guid ids and string keys. Where the
 * C# reads the stream's state (`FetchStreamStateAsync`, the reads node's), the row of `mt_streams` is read.
 */
abstract class MandatoryStreamTypeBehaviorTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun configure(identity: StreamIdentity): DocumentStore = storeOptions { options ->
        options.events { it.streamIdentity(identity).useMandatoryStreamTypeDeclaration(true) }
    }

    private fun newStream(identity: StreamIdentity): Any = if (identity == StreamIdentity.AS_GUID) UUID.randomUUID() else UUID.randomUUID().toString()

    private fun appendTo(session: DocumentSession, stream: Any, vararg events: Any): StreamAction =
        if (stream is UUID) session.events.append(stream, *events) else session.events.append(stream as String, *events)

    private fun startTyped(session: DocumentSession, stream: Any, vararg events: Any): StreamAction =
        if (stream is UUID) session.events.startStream(SimpleAggregate::class.java, stream, *events)
        else session.events.startStream(SimpleAggregateAsString::class.java, stream as String, *events)

    private fun aggregateOf(identity: StreamIdentity): Class<*> =
        if (identity == StreamIdentity.AS_GUID) SimpleAggregate::class.java else SimpleAggregateAsString::class.java

    // =========== Marten: EventSourcingTests/mandatory_stream_type_behavior.cs

    @Test
    fun reject_new_stream_if_stream_type_is_omitted_for_guid_identity() {
        val store = configure(StreamIdentity.AS_GUID)
        store.lightweightSession().use { session ->
            assertThrows(StreamTypeMissingException::class.java) { session.events.startStream(UUID.randomUUID(), listOf(AEvent())) }
            assertThrows(StreamTypeMissingException::class.java) { session.events.startStream(UUID.randomUUID(), AEvent()) }
            assertTrue(session.pendingChanges.streams().isEmpty(), "a refused start queues nothing")
        }
    }

    @Test
    fun reject_new_stream_if_stream_type_is_omitted_for_string_identity() {
        val store = configure(StreamIdentity.AS_STRING)
        store.lightweightSession().use { session ->
            assertThrows(StreamTypeMissingException::class.java) { session.events.startStream(UUID.randomUUID().toString(), listOf(AEvent())) }
            assertThrows(StreamTypeMissingException::class.java) { session.events.startStream(UUID.randomUUID().toString(), AEvent()) }
            assertTrue(session.pendingChanges.streams().isEmpty(), "a refused start queues nothing")
        }
    }

    private fun throwOnAppendWithNoExistingStream(identity: StreamIdentity) {
        val store = configure(identity)
        val streamId = newStream(identity)

        store.lightweightSession().use { session ->
            // a plain append that declares no aggregate type
            appendTo(session, streamId, AEvent())

            val ex = assertThrows(NonExistentStreamException::class.java) { session.saveChanges() }

            // marten#6325: the message says what happened, and does not blame appendOptimistic or appendExclusive,
            // neither of which was called
            assertInstanceOf(MandatoryStreamTypeAppendException::class.java, ex)
            assertEquals(streamId, ex.id())
            val message = ex.message!!
            assertTrue(message.startsWith("Event stream '"), message)
            assertTrue(message.contains(streamId.toString()), message)
            assertTrue(message.contains("does not exist, and this append would start it without a stream type"), message)
            assertTrue(message.contains("useMandatoryStreamTypeDeclaration"), message)
            assertTrue(message.contains("startStream(aggregateType, id, events)"), message)
            assertTrue(message.contains("StreamAction.aggregateType"), message)
            assertFalse(message.contains("appendOptimistic"), message)
            assertFalse(message.contains("appendExclusive"), message)
        }

        // ...and nothing was written
        assertNull(rows.streamRow(streamId))
        assertEquals(0L, rows.select("count(*)", "mt_events", "where type <> 'tombstone'")[0][0])
    }

    @Test
    fun throw_on_append_with_no_existing_stream() = throwOnAppendWithNoExistingStream(StreamIdentity.AS_GUID)

    @Test
    fun throw_on_append_with_no_existing_stream_with_string_identity() = throwOnAppendWithNoExistingStream(StreamIdentity.AS_STRING)

    private fun appendWithADeclaredAggregateTypeStartsTheStream(identity: StreamIdentity) {
        val store = configure(identity)
        val streamId = newStream(identity)
        val aggregate = aggregateOf(identity)

        store.lightweightSession().use { session ->
            val action = appendTo(session, streamId, AEvent(), BEvent())
            assertEquals(StreamActionType.APPEND, action.actionType())
            action.aggregateType(aggregate)
            session.saveChanges()
        }

        // the stream type column is written on insert, as a typed start would write it
        val alias = store.events.registry.aggregateAliasFor(aggregate)
        assertEquals(listOf<Any?>(2L, alias), rows.streamRow(streamId)!!.take(2))

        // the stream exists now, so a later undeclared append is an ordinary append
        store.lightweightSession().use { session ->
            appendTo(session, streamId, CEvent())
            session.saveChanges()
        }
        assertEquals(listOf<Any?>(3L, alias), rows.streamRow(streamId)!!.take(2))
    }

    @Test
    fun append_with_a_declared_aggregate_type_starts_the_stream() = appendWithADeclaredAggregateTypeStartsTheStream(StreamIdentity.AS_GUID)

    @Test
    fun append_with_a_declared_aggregate_type_starts_the_stream_with_string_identity() =
        appendWithADeclaredAggregateTypeStartsTheStream(StreamIdentity.AS_STRING)

    private fun appendOptimisticToAMissingStreamStillNamesAppendOptimistic(identity: StreamIdentity) {
        val store = configure(identity)
        store.lightweightSession().use { session ->
            val ex = assertThrows(NonExistentStreamException::class.java) {
                if (identity == StreamIdentity.AS_GUID) session.events.appendOptimistic(UUID.randomUUID(), AEvent())
                else session.events.appendOptimistic(UUID.randomUUID().toString(), AEvent())
            }

            assertFalse(ex is MandatoryStreamTypeAppendException)
            assertTrue(ex.message!!.contains("appendOptimistic"), ex.message)
        }
    }

    @Test
    fun append_optimistic_to_a_missing_stream_still_names_append_optimistic() =
        appendOptimisticToAMissingStreamStillNamesAppendOptimistic(StreamIdentity.AS_GUID)

    @Test
    fun append_optimistic_to_a_missing_stream_still_names_append_optimistic_with_string_identity() =
        appendOptimisticToAMissingStreamStillNamesAppendOptimistic(StreamIdentity.AS_STRING)

    private fun happyPathAppendEventAfterTheStreamExists(identity: StreamIdentity) {
        val store = configure(identity)
        val streamId = newStream(identity)
        store.lightweightSession().use { session ->
            startTyped(session, streamId, BEvent())
            session.saveChanges()

            appendTo(session, streamId, AEvent())
            session.saveChanges()
        }
        assertEquals(2L, rows.streamVersion(streamId))
    }

    @Test
    fun happy_path_append_event_after_the_stream_exists() = happyPathAppendEventAfterTheStreamExists(StreamIdentity.AS_GUID)

    @Test
    fun happy_path_append_event_after_the_stream_exists_with_string_identity() = happyPathAppendEventAfterTheStreamExists(StreamIdentity.AS_STRING)

    @Test
    fun happy_path_usage_with_guid() {
        val store = configure(StreamIdentity.AS_GUID)
        store.lightweightSession().use { session ->
            session.events.startStream(MyAggregate::class.java, UUID.randomUUID(), AEvent())
            session.saveChanges()
        }
    }

    @Test
    fun happy_path_usage_with_string() {
        val store = configure(StreamIdentity.AS_STRING)
        store.lightweightSession().use { session ->
            session.events.startStream(MyAggregate::class.java, UUID.randomUUID().toString(), AEvent())
            session.saveChanges()
        }
    }

    // =========== the JVM's own

    /** The setting is off by default, as in Marten: an untyped start and an append that starts a stream are stored. */
    @Test
    fun without_the_setting_a_stream_needs_no_type() {
        val store = storeOptions { }
        val started = UUID.randomUUID()
        val appended = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(started, AEvent())
            session.events.append(appended, AEvent())
            session.saveChanges()
        }
        assertEquals(listOf<Any?>(1L, null), rows.streamRow(started)!!.take(2))
        assertEquals(listOf<Any?>(1L, null), rows.streamRow(appended)!!.take(2))
        assertFalse(store.options.events.useMandatoryStreamTypeDeclaration)
    }

    /**
     * The save that refuses an untyped append to a missing stream has drawn a sequence by then: the function ran,
     * and the store refused on reading its answer. So the session knows the number, and a tombstone fills it, as
     * on Marten 10.7.0. Until the tombstones were built this left a gap.
     */
    @Test
    fun the_refused_append_leaves_no_gap_in_the_sequence() {
        val store = configure(StreamIdentity.AS_GUID)
        val existing = UUID.randomUUID()
        store.lightweightSession().use { session ->
            session.events.startStream(SimpleAggregate::class.java, existing, AEvent())
            session.saveChanges()
        }
        val before = rows.select("last_value", "mt_events_sequence")[0][0] as Long
        val refused = UUID.randomUUID()

        store.lightweightSession().use { session ->
            session.events.append(refused, AEvent())
            assertThrows(MandatoryStreamTypeAppendException::class.java) { session.saveChanges() }
        }
        assertTrue(store.tombstones.awaitPending())

        assertEquals(before + 1, rows.select("last_value", "mt_events_sequence")[0][0], "the function drew one sequence")
        assertEquals(listOf<Any?>(before + 1, "tombstone"), rows.select("seq_id, type", "mt_events", "order by seq_id desc limit 1").single(),
            "and a tombstone holds it")
        assertNull(rows.streamRow(refused), "the stream the append would have started is not stored")
    }
}

/** In the JVM's default append mode, `QuickWithServerTimestamps`. */
class MandatoryStreamTypeBehaviorTests : MandatoryStreamTypeBehaviorTestsBase("events_mandatory_stream_type", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

/** The same tests under the `Quick` append mode, in `events_mandatory_stream_type_quick`: the `Quick` rows of Marten's theories. */
class QuickMandatoryStreamTypeBehaviorTests : MandatoryStreamTypeBehaviorTestsBase("events_mandatory_stream_type_quick", EventAppendMode.QUICK)
