package net.jasperfx.marten.events

import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.SharedDatabaseMismatchException
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/**
 * The opt-in event metadata (#43): the correlation id, the causation id, the headers and the user name, each a
 * setting of its own, off by default as in Marten 10. A combination decides the parameters of
 * `mt_quick_append_events` and what an append sends; the four columns of `mt_events` are there whatever is on.
 *
 * The sixteen combinations are numbered by their bits: 1 the correlation id, 2 the causation id, 4 the headers,
 * 8 the user name. What each writes is compared with Marten's rows by the interop harness
 * (`EventMetadataInteropTests`).
 */
class EventMetadataTests : OneOffConfigurationsContext("events_metadata") {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun correlation(combination: Int) = combination and 1 != 0
    private fun causation(combination: Int) = combination and 2 != 0
    private fun headers(combination: Int) = combination and 4 != 0
    private fun userName(combination: Int) = combination and 8 != 0

    private fun combination(combination: Int, identity: StreamIdentity = StreamIdentity.AS_GUID, cleanAll: Boolean = true) =
        storeOptions(cleanAll) {
            it.events { e ->
                e.streamIdentity(identity)
                    .correlationIdEnabled(correlation(combination)).causationIdEnabled(causation(combination))
                    .headersEnabled(headers(combination)).userNameEnabled(userName(combination))
            }
        }

    private fun stampSession() {
        session.correlationId = "session-correlation"
        session.causationId = "session-causation"
        session.lastModifiedBy = "session-user"
        session.setHeader("origin", "session")
        session.setHeader("attempt", 3)
    }

    private fun assertRound(combination: Int, stream: Any) {
        val events = if (stream is UUID) session.events.fetchStream(stream) else session.events.fetchStream(stream as String)
        assertEquals(3, events.size)

        // the first and the third carry the session's values, where the column is on
        for (e in listOf(events[0], events[2])) {
            assertEquals(if (correlation(combination)) "session-correlation" else null, e.correlationId())
            assertEquals(if (causation(combination)) "session-causation" else null, e.causationId())
            assertEquals(if (userName(combination)) "session-user" else null, e.userName())
            assertEquals(if (headers(combination)) "session" else null, e.header("origin")?.toString())
            assertEquals(if (headers(combination)) "3" else null, e.header("attempt")?.toString())
            assertNull(e.header("own"))
        }

        // the second set its own: they are kept over the session's, and a header of its own is kept beside them
        val own = events[1]
        assertEquals(if (correlation(combination)) "own-correlation" else null, own.correlationId())
        assertEquals(if (causation(combination)) "own-causation" else null, own.causationId())
        assertEquals(if (userName(combination)) "own-user" else null, own.userName())
        assertEquals(if (headers(combination)) "kept" else null, own.header("own")?.toString())
        // JasperFx's ProcessMetadata sets every header of the session on the event: the session's value wins a shared key
        assertEquals(if (headers(combination)) "session" else null, own.header("origin")?.toString())

        // and the rows hold exactly that: a column that is off stays NULL
        val stored = rows.select("correlation_id, causation_id, user_name, headers is null", "mt_events", "where stream_id = ? order by version", stream)
        assertEquals(3, stored.size)
        for ((i, row) in stored.withIndex()) {
            val prefix = if (i == 1) "own" else "session"
            assertEquals(if (correlation(combination)) "$prefix-correlation" else null, row[0], "correlation_id of event ${i + 1}")
            assertEquals(if (causation(combination)) "$prefix-causation" else null, row[1], "causation_id of event ${i + 1}")
            assertEquals(if (userName(combination)) "$prefix-user" else null, row[2], "user_name of event ${i + 1}")
            assertEquals(!headers(combination), row[3], "headers of event ${i + 1}")
        }
    }

    private fun assertFunctionTakes(combination: Int) {
        val arguments = rows.functionDefinition("mt_quick_append_events").substringBefore("RETURNS")
        assertEquals(correlation(combination), arguments.contains("correlation_ids"), arguments)
        assertEquals(causation(combination), arguments.contains("causation_ids"), arguments)
        assertEquals(headers(combination), arguments.contains("headers"), arguments)
        assertEquals(userName(combination), arguments.contains("user_names"), arguments)
    }

    // Marten: flexible_event_metadata (each setting on and off), Bug_4414_closed_shape_quick_write_path
    // .quick_round_trip_with_scalar_metadata, Bug_4416_closed_shape_metadata_binders
    // .scalar_metadata_binders_round_trip_under_closed_shape_storage, .headers_round_trip_under_closed_shape_storage,
    // .all_metadata_binders_together_round_trip; every one of the sixteen combinations here
    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15])
    fun each_combination_of_the_metadata_settings_writes_and_reads_what_is_on_for_a_guid_stream(combination: Int) {
        combination(combination)
        stampSession()

        val streamId = UUID.randomUUID()
        val action = session.events.startStream(streamId, QuestStarted("Metadata"), MembersJoined(1, "Bree", listOf("Frodo")))
        action.events()[1].correlationId("own-correlation").causationId("own-causation").userName("own-user").withHeader("own", "kept").withHeader("origin", "event")
        session.saveChanges()
        session.events.append(streamId, MembersDeparted(listOf("Frodo")))
        session.saveChanges()

        assertRound(combination, streamId)
        assertFunctionTakes(combination)
        // and the function the store wrote is the one its model describes: nothing is left to migrate
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15])
    fun each_combination_of_the_metadata_settings_writes_and_reads_what_is_on_for_a_string_stream(combination: Int) {
        combination(combination, StreamIdentity.AS_STRING)
        stampSession()

        val key = "quest-" + UUID.randomUUID()
        val action = session.events.startStream(key, QuestStarted("Metadata"), MembersJoined(1, "Bree", listOf("Frodo")))
        action.events()[1].correlationId("own-correlation").causationId("own-causation").userName("own-user").withHeader("own", "kept").withHeader("origin", "event")
        session.saveChanges()
        session.events.append(key, MembersDeparted(listOf("Frodo")))
        session.saveChanges()

        assertRound(combination, key)
        assertFunctionTakes(combination)
        // and the function the store wrote is the one its model describes: nothing is left to migrate
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // Marten: EventGraphTests / MetadataConfig: every optional column is off unless asked for (Marten 10)
    @Test
    fun event_metadata_is_off_by_default() {
        val metadata = StoreOptions.builder(NoDatabase).build().events.metadata
        assertFalse(metadata.correlationIdEnabled)
        assertFalse(metadata.causationIdEnabled)
        assertFalse(metadata.headersEnabled)
        assertFalse(metadata.userNameEnabled)

        val all = StoreOptions.builder(NoDatabase).events { it.enableAllMetadata() }.build().events.metadata
        assertTrue(all.correlationIdEnabled && all.causationIdEnabled && all.headersEnabled && all.userNameEnabled)
    }

    // Marten: Bug_4414_closed_shape_quick_write_path.quick_round_trip_guid_identity (the stream's state is read from its row)
    @Test
    fun quick_round_trip_guid_identity() {
        val streamId = UUID.randomUUID()
        store.lightweightSession().use { s ->
            s.events.startStream(streamId, QuestStarted("Quick Quest"), MembersJoined(1, "Shire", listOf("Frodo", "Sam")))
            s.saveChanges()
        }
        store.lightweightSession().use { s ->
            s.events.append(streamId, MembersDeparted(listOf("Sam")))
            s.saveChanges()
        }

        assertEquals(3L, rows.streamVersion(streamId))
        val events = store.querySession().use { it.events.fetchStream(streamId) }
        assertEquals(listOf(1L, 2L, 3L), events.map { it.version() })
        assertEquals(streamId, events[0].streamId())
        assertEquals("Quick Quest", (events[0].data() as QuestStarted).name)
        assertEquals(listOf("Frodo", "Sam"), (events[1].data() as MembersJoined).members)
        assertEquals(listOf("Sam"), (events[2].data() as MembersDeparted).members)
    }

    // Marten: Bug_4414_closed_shape_quick_write_path.quick_round_trip_string_identity
    @Test
    fun quick_round_trip_string_identity() {
        storeOptions { it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING) } }
        val key = "quest-" + UUID.randomUUID().toString().replace("-", "")
        store.lightweightSession().use { s ->
            s.events.startStream(key, QuestStarted("Quick String Quest"))
            s.saveChanges()
        }
        store.lightweightSession().use { s ->
            s.events.append(key, MembersJoined(1, "Rivendell", listOf("Aragorn")))
            s.saveChanges()
        }

        assertEquals(2L, rows.streamVersion(key))
        val events = store.querySession().use { it.events.fetchStream(key) }
        assertEquals(2, events.size)
        assertEquals(key, events[0].streamKey())
        assertEquals(key, events[1].streamKey())
    }

    // Marten: always_create_event_store_objects.cheap_objects_exist_with_every_flag_off (the flags the JVM has: the
    // skipping and advanced-tracking objects are always part of the JVM's event store)
    @Test
    fun cheap_objects_exist_with_every_flag_off() {
        combination(0)
        store.storage.ensureEventStorageExists()
        store.storage.applyAllConfiguredChangesToDatabase()

        for (column in listOf("is_skipped", "correlation_id", "causation_id", "headers", "user_name")) {
            assertTrue(rows.columnType("mt_events", column) != null, "mt_events has $column with every setting off")
        }
        assertEquals(0L, rows.count("mt_high_water_skips"), "the table is there")
        assertTrue(rows.functionDefinition("mt_mark_progression_with_skip").isNotEmpty())

        // Nothing to migrate afterwards: the store with the settings off does not see these as extras
        store.storage.assertDatabaseMatchesConfiguration()
    }

    // Marten: always_create_event_store_objects.a_flags_off_store_does_not_drop_what_a_flags_on_store_created. The
    // flags of that test are always on in the JVM store; the settings a JVM store can differ in are the metadata's,
    // and a store with other ones is refused by the shared-database startup check before it changes anything.
    @Test
    fun a_store_with_other_metadata_settings_is_refused_and_drops_nothing() {
        val on = combination(15)
        on.storage.applyAllConfiguredChangesToDatabase()
        session.correlationId = "kept"
        val streamId = session.events.startNewStream(Quest::class.java, QuestStarted("On")).id()
        session.saveChanges()

        val off = separateStore { it.autoCreate(AutoCreate.ALL) }
        val refused = assertThrows(SharedDatabaseMismatchException::class.java) { off.storage.applyAllConfiguredChangesToDatabase() }
        assertTrue(refused.message!!.contains("Events.MetadataConfig: CorrelationIdEnabled = false, CausationIdEnabled = false, HeadersEnabled = false, UserNameEnabled = false"), refused.message)
        assertThrows(SharedDatabaseMismatchException::class.java) { off.lightweightSession().use { it.events.fetchStream(streamId) } }

        for (column in listOf("correlation_id", "causation_id", "headers", "user_name")) {
            assertTrue(rows.columnType("mt_events", column) != null, "the refused store dropped nothing: $column")
        }
        assertFunctionTakes(15)
        assertEquals("kept", rows.select("correlation_id", "mt_events", "where stream_id = ?", streamId).single()[0], "and what the column held")
    }

    // Marten: Bug_2103_able_to_add_metadata_tables_in_migrations_to_events_table.should_add_new_metadata_table.
    // Marten migrates the function in place. The JVM store's shared-database startup check (#32) refuses a function
    // of another form, since a .NET store may be calling it, and asks for the function to be dropped first.
    @Test
    fun should_add_new_metadata_table() {
        storeOptions(true) {
            it.autoCreate(AutoCreate.NONE)
            it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING).addEventType(AEvent::class.java) }
        }
        store.storage.applyAllConfiguredChangesToDatabase()

        storeOptions(false) {
            it.autoCreate(AutoCreate.NONE)
            it.events { e -> e.streamIdentity(StreamIdentity.AS_STRING).addEventType(AEvent::class.java).headersEnabled(true) }
        }
        val refused = assertThrows(SharedDatabaseMismatchException::class.java) { store.storage.applyAllConfiguredChangesToDatabase() }
        assertTrue(refused.message!!.contains("Events.MetadataConfig: HeadersEnabled = true"), refused.message)
        assertTrue(refused.message!!.contains("drop the function"), refused.message)

        rows.dropFunction("mt_quick_append_events")
        store.storage.applyAllConfiguredChangesToDatabase()
        store.storage.assertDatabaseMatchesConfiguration()

        session.setHeader("color", "blue")
        val key = UUID.randomUUID().toString()
        session.events.append(key, QuestStarted())
        session.saveChanges()
        assertEquals("blue", session.events.fetchStream(key).single().header("color"))
    }

    /**
     * Every move from one combination to another on a schema that has events: the store with the new settings is
     * refused until the function is dropped, then writes its own, one function of the name, and the rows stay.
     */
    @Test
    fun a_store_can_move_between_the_metadata_settings_on_a_schema_with_events() {
        combination(0)
        val streamId = session.events.startNewStream(Quest::class.java, QuestStarted("First")).id()
        session.saveChanges()

        for (next in listOf(15, 5, 10, 0, 8, 7)) {
            combination(next, cleanAll = false)
            assertThrows(SharedDatabaseMismatchException::class.java) { store.storage.applyAllConfiguredChangesToDatabase() }
            rows.dropFunction("mt_quick_append_events")
            store.storage.applyAllConfiguredChangesToDatabase()
            assertEquals(1L, rows.functionCount("mt_quick_append_events"), "one function of the name after the move to $next")

            stampSession()
            session.events.append(streamId, MembersJoined(next, "Somewhere", emptyList()))
            session.saveChanges()
            assertFunctionTakes(next)
            store.storage.assertDatabaseMatchesConfiguration()

            val last = session.events.fetchStream(streamId).last()
            assertEquals(if (correlation(next)) "session-correlation" else null, last.correlationId(), "combination $next")
            assertEquals(if (causation(next)) "session-causation" else null, last.causationId(), "combination $next")
            assertEquals(if (userName(next)) "session-user" else null, last.userName(), "combination $next")
            assertEquals(if (headers(next)) "session" else null, last.header("origin")?.toString(), "combination $next")
        }
        assertEquals(7L, rows.streamVersion(streamId))
    }
}
