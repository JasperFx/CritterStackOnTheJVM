package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.PagedEvents
import net.jasperfx.events.StorageConstants
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.Tombstone
import net.jasperfx.events.UnknownEventTypeException
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.sql.SQLException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource

/** Marten's `event_diagnostics_metadata_filter_tests.EventMetaPayload`. */
class EventMetaPayload(var index: Int = 0)

/**
 * A query over the events of every stream by a criteria object, `session.events.queryEvents(EventQuery)` (#44), in
 * the schema `events_query`: Marten 10.7.0's tests by name, each under the file it is from, and the JVM's own for
 * what Marten's results were measured to be (the throwaway console of the node's plan). The filters themselves are
 * `EventQueryCompliance`'s.
 *
 * - `DocumentDbTests/Metadata/event_diagnostics_metadata_filter_tests.cs`, all seven.
 *
 * Marten runs these on its default append mode alone. Here each runs under the default mode and under `Quick` (a
 * leaf class each): the query is the same statements in both, over rows the two modes write differently.
 */
abstract class EventQueryTestsBase(schema: String, mode: EventAppendMode) : AppendModeContext(schema, mode) {
    private val rows = TestRows({ dataSource() }, { schemaName })

    private fun page(query: EventQuery.Builder, store: DocumentStore = this.store): PagedEvents =
        store.querySession().use { it.events.queryEvents(query.build()) }

    private fun wide(): EventQuery.Builder = EventQuery.builder().pageSize(1000)

    private fun sequences(page: PagedEvents): List<Long> = page.events().map { it.sequence() }

    private fun appended(store: DocumentStore, streamId: UUID, vararg events: Any) {
        store.lightweightSession().use {
            it.events.append(streamId, *events)
            it.saveChanges()
        }
    }

    /** Two streams of three and two events, a save for each stream; returns their ids. */
    private fun twoStreams(store: DocumentStore = this.store): Pair<UUID, UUID> {
        val one = UUID.randomUUID()
        val two = UUID.randomUUID()
        appended(store, one, AEvent(), BEvent(), CEvent())
        appended(store, two, AEvent(), DEvent())
        return one to two
    }

    // =========== Marten: event_diagnostics_metadata_filter_tests

    private fun metadataStore(correlation: Boolean = true, causation: Boolean = true, userName: Boolean = true): DocumentStore = storeOptions { options ->
        options.events {
            it.streamIdentity(StreamIdentity.AS_STRING)
            it.correlationIdEnabled(correlation).causationIdEnabled(causation).userNameEnabled(userName)
            it.addEventType(EventMetaPayload::class.java)
        }
    }

    /**
     * Eight events whose metadata cover every (correlation, causation, user) combination, one session each, on one
     * stream: Marten's `seedMatrixOfEightEvents`.
     */
    private fun seedMatrixOfEightEvents(store: DocumentStore): String {
        val streamKey = "metadata-matrix-" + UUID.randomUUID().toString().replace("-", "")
        for (i in 0 until 8) {
            store.lightweightSession().use { session ->
                session.correlationId = if (i and 0b100 == 0) "c0" else "c1"
                session.causationId = if (i and 0b010 == 0) "u0" else "u1"
                session.lastModifiedBy = if (i and 0b001 == 0) "n0" else "n1"
                session.events.append(streamKey, EventMetaPayload(i))
                session.saveChanges()
            }
        }
        return streamKey
    }

    @ParameterizedTest
    @CsvSource(
        nullValues = ["null"],
        value = [
            "null, null, null, 0 1 2 3 4 5 6 7",
            "c0, null, null, 0 1 2 3",
            "null, u0, null, 0 1 4 5",
            "null, null, n0, 0 2 4 6",
            "c0, u0, null, 0 1",
            "c0, null, n0, 0 2",
            "null, u0, n0, 0 4",
            "c0, u0, n0, 0",
        ],
    )
    fun every_filter_combo_returns_the_expected_subset(corr: String?, caus: String?, user: String?, expected: String) {
        val store = metadataStore()
        seedMatrixOfEightEvents(store)
        val expectedIndices = expected.split(' ').map { it.toInt() }

        val result = page(EventQuery.builder().pageNumber(1).pageSize(50).correlationId(corr).causationId(caus).userName(user), store)

        assertEquals(expectedIndices.size.toLong(), result.totalCount())
        assertEquals(expectedIndices, result.events().map { (it.data() as EventMetaPayload).index }.sorted())
    }

    @Test
    fun filter_on_an_unmatched_value_returns_zero_events() {
        val store = metadataStore()
        seedMatrixOfEightEvents(store)

        val result = page(EventQuery.builder().pageNumber(1).pageSize(50).correlationId("no-such-correlation"), store)

        assertEquals(0L, result.totalCount())
        assertEquals(0, result.events().size)
    }

    @Test
    fun filter_is_refused_by_name_when_correlation_id_column_is_disabled() {
        val store = metadataStore(correlation = false)
        seedMatrixOfEightEvents(store)

        // jasperfx#737: a store that does not capture the column must refuse the filter by name, never silently
        // return unfiltered results that read as filtered.
        val ex = assertThrows(UnsupportedOperationException::class.java) {
            page(EventQuery.builder().pageNumber(1).pageSize(50).correlationId("c0"), store)
        }
        assertTrue(ex.message!!.contains("EventQuery.correlationId"), ex.message)
    }

    @Test
    fun filter_is_refused_by_name_when_causation_id_column_is_disabled() {
        val store = metadataStore(causation = false)
        seedMatrixOfEightEvents(store)

        val ex = assertThrows(UnsupportedOperationException::class.java) {
            page(EventQuery.builder().pageNumber(1).pageSize(50).causationId("u0"), store)
        }
        assertTrue(ex.message!!.contains("EventQuery.causationId"), ex.message)
    }

    @Test
    fun filter_is_refused_by_name_when_user_name_column_is_disabled() {
        val store = metadataStore(userName = false)
        seedMatrixOfEightEvents(store)

        val ex = assertThrows(UnsupportedOperationException::class.java) {
            page(EventQuery.builder().pageNumber(1).pageSize(50).userName("n0"), store)
        }
        assertTrue(ex.message!!.contains("EventQuery.userName"), ex.message)
    }

    @Test
    fun a_disabled_column_filter_alongside_enabled_ones_still_refuses_the_whole_query() {
        val store = metadataStore(causation = false)
        seedMatrixOfEightEvents(store)

        // The guard rail refuses the query outright, naming only the unsupported field.
        val ex = assertThrows(UnsupportedOperationException::class.java) {
            page(EventQuery.builder().pageNumber(1).pageSize(50).correlationId("c0").causationId("u0").userName("n0"), store)
        }
        assertTrue(ex.message!!.contains("EventQuery.causationId"), ex.message)
        assertFalse(ex.message!!.contains("EventQuery.correlationId"), ex.message)
    }

    @Test
    fun existing_EventTypeName_and_StreamKey_filters_compose_with_AND_metadata_filters() {
        val store = metadataStore()
        val streamKey = seedMatrixOfEightEvents(store)

        // Narrow by both event type AND the correlation id: both apply, returning 4 events.
        val typeAndCorr = page(EventQuery.builder().pageNumber(1).pageSize(50).eventTypeName("event_meta_payload").correlationId("c0"), store)
        assertEquals(4L, typeAndCorr.totalCount())

        // The same with an event type that no seeded event matches: empty.
        val noSuchType = page(EventQuery.builder().pageNumber(1).pageSize(50).eventTypeName("not_a_real_event").correlationId("c0"), store)
        assertEquals(0L, noSuchType.totalCount())

        // the JVM's own: the stream's key, which the C# fact names and does not use
        assertEquals(4L, page(EventQuery.builder().streamId(streamKey).correlationId("c0"), store).totalCount())
        assertEquals(0L, page(EventQuery.builder().streamId(streamKey + "x").correlationId("c0"), store).totalCount())
    }

    // =========== the JVM's own: the statements are Marten's (measured), sent as one composite

    @Test
    fun the_count_and_the_page_are_martens_statements_in_one_composite() {
        val store = storeOptions { options -> options.events { it.enableAllMetadata() } }
        val (one, _) = twoStreams(store)
        val from = Instant.now().minus(1, ChronoUnit.DAYS)
        val query = EventQuery.builder().sequenceCeiling(100L).sequenceFloor(1L).timestampTo(Instant.now().plus(1, ChronoUnit.DAYS)).timestampFrom(from)
            .userName("helen").causationId("cause").correlationId("corr").streamId(one.toString()).eventTypeNames("a_event", "b_event")
        page(query, store)
        sql.clear()
        page(query, store)

        val statements = sql.statements().single().split(";")
        assertEquals(2, statements.size)
        val where = " as d where d.seq_id <= ? and d.seq_id >= ? and d.timestamp <= ?::timestamptz and d.timestamp >= ?::timestamptz" +
            " and d.user_name = ? and d.causation_id = ? and d.correlation_id = ? and d.stream_id = ? and d.type = ANY(?) and d.is_archived = FALSE"
        val events = rows.table("mt_events").toString()
        // Marten's text, around the table's name as the store writes it
        val count = "select count(*) as number from "
        assertTrue(statements[0].startsWith(count) && statements[0].endsWith(where), statements[0])
        assertEquals(events, statements[0].removePrefix(count).removeSuffix(where), statements[0])
        val columns = "select d.id, d.type, d.version, d.data, d.seq_id, d.stream_id, d.timestamp, d.tenant_id, d.mt_dotnet_type, " +
            "d.correlation_id, d.causation_id, d.headers, d.user_name, d.is_archived from "
        val paged = where + " order by d.seq_id OFFSET ? LIMIT ?"
        assertTrue(statements[1].startsWith(columns) && statements[1].endsWith(paged), statements[1])
        assertEquals(events, statements[1].removePrefix(columns).removeSuffix(paged), statements[1])
    }

    @Test
    fun one_type_name_is_compared_and_several_are_an_array() {
        twoStreams()
        sql.clear()
        assertEquals(2L, page(wide().eventTypeName("a_event")).totalCount())
        assertEquals(2L, page(wide().eventTypeNames("a_event")).totalCount())
        assertEquals(2L, page(wide().eventTypeName("a_event").eventTypeNames("a_event")).totalCount())
        assertEquals(3L, page(wide().eventTypeName("a_event").eventTypeNames("d_event", "a_event", "nope")).totalCount())

        val statements = sql.statements()
        assertEquals(4, statements.size)
        for (statement in statements.take(3)) assertTrue(statement.contains(" where d.type = ? and d.is_archived = FALSE"), statement)
        assertTrue(statements[3].contains(" where d.type = ANY(?) and d.is_archived = FALSE"), statements[3])
    }

    // =========== the JVM's own: paging, as Marten 10.7.0 answers it (measured)

    @Test
    fun a_query_with_no_filter_is_the_first_fifty_events_of_the_store() {
        val streamId = UUID.randomUUID()
        for (save in 0 until 5) appended(store, streamId, *Array(11) { AEvent() })

        val first = page(EventQuery.builder())
        assertEquals(55L, first.totalCount())
        assertEquals(1, first.pageNumber())
        assertEquals(50, first.pageSize())
        assertEquals((1L..50L).toList(), first.events().map { it.version() })
        assertEquals(sequences(first).sorted(), sequences(first))

        val second = page(EventQuery.builder().pageNumber(2))
        assertEquals(55L, second.totalCount())
        assertEquals((51L..55L).toList(), second.events().map { it.version() })

        assertEquals(first.events().map { it.id() }, page(EventQuery.all().toBuilder()).events().map { it.id() })
    }

    @Test
    fun a_page_number_below_one_is_the_first_page() {
        twoStreams()
        val first = page(EventQuery.builder().pageSize(2))

        for (number in listOf(0, -3, Int.MIN_VALUE)) {
            val answer = page(EventQuery.builder().pageNumber(number).pageSize(2))
            assertEquals(1, answer.pageNumber())
            assertEquals(5L, answer.totalCount())
            assertEquals(sequences(first), sequences(answer))
        }
    }

    @Test
    fun a_page_past_the_end_and_a_page_of_no_events_are_empty_and_keep_the_total() {
        twoStreams()

        val past = page(EventQuery.builder().pageNumber(9).pageSize(2))
        assertTrue(past.events().isEmpty())
        assertEquals(5L, past.totalCount())
        assertEquals(9, past.pageNumber())

        // where Marten's int offset wraps, the JVM's does not
        val far = page(EventQuery.builder().pageNumber(Int.MAX_VALUE).pageSize(Int.MAX_VALUE))
        assertTrue(far.events().isEmpty())
        assertEquals(5L, far.totalCount())

        val none = page(EventQuery.builder().pageSize(0))
        assertTrue(none.events().isEmpty())
        assertEquals(5L, none.totalCount())
        assertEquals(0, none.pageSize())
    }

    /** Marten sends it: the count runs, and the server refuses the page's LIMIT (2201W). The JVM refuses the call. */
    @Test
    fun a_negative_page_size_is_refused_at_the_call() {
        twoStreams()
        sql.clear()

        val refused = assertThrows(IllegalArgumentException::class.java) { page(EventQuery.builder().pageSize(-1)) }

        assertTrue(refused.message!!.contains("-1"), refused.message)
        assertTrue(sql.statements().isEmpty())
    }

    // =========== the JVM's own: the stream filter, which Marten reads by the text's shape (measured)

    @Test
    fun a_stream_of_guid_ids_is_named_by_any_text_dotnet_reads_as_that_guid() {
        val (one, two) = twoStreams()
        val plain = one.toString()
        val forms = listOf(
            plain, plain.uppercase(), plain.replace("-", ""), "{$plain}", "(${plain.uppercase()})", "  $plain\t",
            "{0x" + plain.substring(0, 8) + ",0x" + plain.substring(9, 13) + ",0x" + plain.substring(14, 18) + ",{" +
                (plain.substring(19, 23) + plain.substring(24)).chunked(2).joinToString(",") { "0x$it" } + "}}",
        )

        for (form in forms) {
            val answer = page(wide().streamId(form))
            assertEquals(3L, answer.totalCount(), form)
            assertTrue(answer.events().all { it.streamId() == one }, form)
        }
        assertEquals(2L, page(wide().streamId(two.toString())).totalCount())
        assertEquals(0L, page(wide().streamId(UUID.randomUUID().toString())).totalCount())
    }

    /**
     * Marten reads a text that is no Guid as a stream key, which a store of Guid ids has none of: its statement
     * compares a member of the event's body no event has, and finds nothing (measured). The JVM sends nothing.
     */
    @Test
    fun a_text_that_is_no_guid_names_no_stream_of_a_store_of_guid_ids_and_sends_nothing() {
        twoStreams()
        sql.clear()

        for (text in listOf("party-1", "", " ", "1-2-3-4-5")) {
            val answer = page(EventQuery.builder().streamId(text).pageNumber(3).pageSize(7))
            assertEquals(0L, answer.totalCount(), text)
            assertTrue(answer.events().isEmpty(), text)
            assertEquals(3, answer.pageNumber())
            assertEquals(7, answer.pageSize())
        }
        assertTrue(sql.statements().isEmpty())
    }

    @Test
    fun a_stream_of_string_keys_is_named_by_its_key_as_it_is() {
        val store = storeOptions { options -> options.events { it.streamIdentity(StreamIdentity.AS_STRING) } }
        store.lightweightSession().use {
            it.events.startStream("party-1", AEvent(), BEvent())
            it.events.startStream("Party-1", CEvent())
            it.events.startStream(" party-1", DEvent())
            it.saveChanges()
        }

        assertEquals(listOf("party-1", "party-1"), page(wide().streamId("party-1"), store).events().map { it.streamKey() })
        assertEquals(1L, page(wide().streamId("Party-1"), store).totalCount())
        assertEquals(1L, page(wide().streamId(" party-1"), store).totalCount())
        assertEquals(0L, page(wide().streamId("party-1 "), store).totalCount())
        assertEquals(0L, page(wide().streamId(""), store).totalCount())
        assertNull(page(wide().streamId("party-1"), store).events()[0].streamId())
    }

    /**
     * Marten 10.7.0, measured: on a store of string keys a text that is a Guid's is read as a Guid id, which the
     * store has none of, so a stream whose key is such a text (what `startNewStream` gives a stream) is not found
     * by this filter. **The behaviour follows Marten 10.7.0** (the owner's answer on the node: follow Marten), and
     * is filed upstream as JasperFx/marten#6461: revisit this test when a Marten release with that fix is taken.
     * The JVM sends nothing where Marten sends a statement that finds nothing.
     */
    @Test
    fun a_key_that_is_a_guids_text_is_not_found_on_a_store_of_string_keys_as_in_marten() {
        val store = storeOptions { options -> options.events { it.streamIdentity(StreamIdentity.AS_STRING) } }
        val key = UUID.randomUUID().toString()
        store.lightweightSession().use {
            it.events.startStream(key, AEvent(), BEvent())
            it.saveChanges()
        }
        sql.clear()

        assertEquals(0L, page(wide().streamId(key), store).totalCount())
        assertEquals(0L, page(wide().streamId("{$key}"), store).totalCount())
        assertTrue(sql.statements().isEmpty())

        // the stream is there, and every other read finds it
        assertEquals(2L, page(wide(), store).totalCount())
        store.querySession().use { assertEquals(2, it.events.fetchStream(key).size) }
    }

    // =========== the JVM's own: the windows

    @Test
    fun a_timestamp_bound_is_cut_to_the_microsecond_the_column_holds() {
        val streamId = UUID.randomUUID()
        for (event in listOf(AEvent(), BEvent(), CEvent())) {
            appended(store, streamId, event)
            Thread.sleep(3)
        }
        val events = page(wide()).events()
        val second = events[1].timestamp()!!

        // nanoseconds within the microsecond do not move the bound, on either end
        assertEquals(listOf(1L, 2L), page(wide().timestampTo(second.plusNanos(999))).events().map { it.version() })
        assertEquals(listOf(2L, 3L), page(wide().timestampFrom(second.plusNanos(999))).events().map { it.version() })
        assertEquals(listOf(2L), page(wide().timestampFrom(second).timestampTo(second.plusNanos(1))).events().map { it.version() })
    }

    @Test
    fun a_timestamp_bound_beyond_the_years_a_column_holds_is_its_infinity() {
        twoStreams()

        assertEquals(5L, page(wide().timestampFrom(Instant.MIN).timestampTo(Instant.MAX)).totalCount())
        assertEquals(0L, page(wide().timestampTo(Instant.MIN)).totalCount())
        assertEquals(0L, page(wide().timestampFrom(Instant.MAX)).totalCount())
    }

    @Test
    fun a_sequence_bound_below_one_or_beyond_every_event_is_compared_as_it_is() {
        twoStreams()

        assertEquals(5L, page(wide().sequenceFloor(Long.MIN_VALUE).sequenceCeiling(Long.MAX_VALUE)).totalCount())
        assertEquals(0L, page(wide().sequenceCeiling(0L)).totalCount())
        assertEquals(0L, page(wide().sequenceFloor(Long.MAX_VALUE)).totalCount())
    }

    // =========== the JVM's own: which events a query reads (Marten 10.7.0, measured)

    @Test
    fun an_event_of_a_query_is_the_event_a_stream_read_gives() {
        val store = storeOptions { options -> options.events { it.enableAllMetadata() } }
        val streamId = UUID.randomUUID()
        store.lightweightSession().use {
            it.correlationId = "corr"
            it.causationId = "cause"
            it.lastModifiedBy = "helen"
            it.setHeader("k", "v")
            it.events.startStream(Quest::class.java, streamId, QuestStarted("Away"), MonsterSlayed("Troll"))
            it.saveChanges()
        }

        store.querySession().use { query ->
            val fetched = query.events.fetchStream(streamId)
            val queried = query.events.queryEvents(EventQuery.builder().streamId(streamId.toString()).build()).events()

            assertEquals(2, queried.size)
            for ((expected, actual) in fetched.zip(queried)) {
                assertEquals(expected.id(), actual.id())
                assertEquals(expected.version(), actual.version())
                assertEquals(expected.sequence(), actual.sequence())
                assertEquals(expected.data()!!.javaClass, actual.data()!!.javaClass)
                assertEquals(expected.streamId(), actual.streamId())
                assertEquals(expected.timestamp(), actual.timestamp())
                assertEquals(expected.tenantId(), actual.tenantId())
                assertEquals(expected.eventTypeName(), actual.eventTypeName())
                assertEquals("corr", actual.correlationId())
                assertEquals("cause", actual.causationId())
                assertEquals("helen", actual.userName())
                assertEquals("v", actual.header("k"))
                assertFalse(actual.isArchived)
            }
            assertEquals("Away", (queried[0].data() as QuestStarted).name)
            assertEquals("Troll", (queried[1].data() as MonsterSlayed).name)
        }
    }

    @Test
    fun archived_events_are_left_out_of_the_page_and_of_the_total() {
        val (one, two) = twoStreams()
        assertEquals(1, rows.update("mt_streams", "is_archived = TRUE", "where id = ?", two))
        assertEquals(2, rows.update("mt_events", "is_archived = TRUE", "where stream_id = ?", two))

        val all = page(wide())
        assertEquals(3L, all.totalCount())
        assertTrue(all.events().all { it.streamId() == one })
        assertEquals(0L, page(wide().streamId(two.toString())).totalCount())
        assertEquals(1L, page(wide().eventTypeName("a_event")).totalCount())
    }

    /** A stream read leaves a skipped event out; this query does not, as in Marten. */
    @Test
    fun an_event_marked_as_skipped_is_returned() {
        val (one, _) = twoStreams()
        val second = store.querySession().use { it.events.fetchStream(one)[1] }
        assertEquals(1, rows.update("mt_events", "is_skipped = TRUE", "where id = ?", second.id()))

        assertEquals(5L, page(wide()).totalCount())
        assertEquals(listOf(1L, 2L, 3L), page(wide().streamId(one.toString())).events().map { it.version() })
        store.querySession().use { assertEquals(listOf(1L, 3L), it.events.fetchStream(one).map { e -> e.version() }) }
    }

    @Test
    fun the_tombstones_of_a_failed_save_are_events_of_the_query() {
        val streamId = UUID.randomUUID()
        appended(store, streamId, AEvent())
        store.lightweightSession().use { session ->
            session.events.append(streamId, BEvent(), CEvent())
            session.queueOperation(FailingOperation())
            assertThrows(ArithmeticException::class.java) { session.saveChanges() }
        }
        assertTrue(store.tombstones.awaitPending())

        val all = page(wide())
        assertEquals(3L, all.totalCount())
        assertInstanceOf(AEvent::class.java, all.events()[0].data())
        assertInstanceOf(Tombstone::class.java, all.events()[1].data())
        assertInstanceOf(Tombstone::class.java, all.events()[2].data())

        assertEquals(2L, page(wide().eventTypeName("tombstone")).totalCount())
        assertEquals(2L, page(wide().streamId(store.events.tombstoneStreamId.toString())).totalCount())
        // a tombstone's time is the column's `-infinity`
        assertEquals(2L, page(wide().timestampTo(Instant.MIN)).totalCount())
        assertEquals(1L, page(wide().timestampFrom(Instant.EPOCH)).totalCount())
    }

    @Test
    fun a_row_of_a_type_nobody_knows_fails_the_page_it_is_on() {
        val (one, _) = twoStreams()
        val second = store.querySession().use { it.events.fetchStream(one)[1] }
        assertEquals(1, rows.update("mt_events", "mt_dotnet_type = null, type = ?", "where id = ?", "written_elsewhere", second.id()))

        val failure = assertThrows(UnknownEventTypeException::class.java) { page(wide()) }
        assertEquals("written_elsewhere", failure.eventTypeName())
        assertEquals(second.sequence(), failure.sequence())
        assertThrows(UnknownEventTypeException::class.java) { page(wide().eventTypeName("written_elsewhere")) }

        // a page or a filter that leaves the row out reads the rest, and the total counts the row
        val firstPage = page(EventQuery.builder().pageSize(1))
        assertEquals(5L, firstPage.totalCount())
        assertEquals(1, firstPage.events().size)
        assertEquals(1L, page(wide().eventTypeName("b_event").eventTypeNames("c_event")).totalCount())
    }

    // =========== the JVM's own: the tenant filter on a store whose events have no tenancy (Marten 10.7.0, measured)

    @Test
    fun a_tenant_named_on_a_single_tenanted_store_is_compared_with_the_column() {
        twoStreams()

        assertEquals(5L, page(wide().tenantId("*DEFAULT*")).totalCount())
        assertEquals(0L, page(wide().tenantId("other")).totalCount())
        assertEquals(0L, page(wide().tenantId("")).totalCount())
    }

    // =========== the JVM's own: the session

    @Test
    fun a_query_session_and_a_document_session_read_the_same() {
        val (one, _) = twoStreams()
        val query = EventQuery.builder().streamId(one.toString()).build()

        val fromQuery = store.querySession().use { it.events.queryEvents(query) }
        val fromDocument = store.lightweightSession().use { it.events.queryEvents(query) }
        val fromIdentity = store.identitySession().use { it.events.queryEvents(query) }

        assertEquals(fromQuery.events().map { it.id() }, fromDocument.events().map { it.id() })
        assertEquals(fromQuery.events().map { it.id() }, fromIdentity.events().map { it.id() })
        assertEquals(3L, fromDocument.totalCount())
    }

    @Test
    fun a_query_does_not_see_the_sessions_own_pending_events() {
        val (one, _) = twoStreams()

        session.events.append(one, DEvent())
        assertEquals(5L, session.events.queryEvents(EventQuery.all()).totalCount())
        assertTrue(session.pendingChanges.hasOutstandingWork())

        session.saveChanges()
        assertEquals(6L, session.events.queryEvents(EventQuery.all()).totalCount())
    }

    @Test
    fun a_closed_session_reads_nothing() {
        val query = store.querySession()
        query.close()

        assertThrows(IllegalStateException::class.java) { query.events.queryEvents(EventQuery.all()) }
    }

    @Test
    fun a_page_cannot_be_changed() {
        twoStreams()
        val answer = page(wide())

        assertThrows(UnsupportedOperationException::class.java) { answer.events().removeAt(0) }
    }

    // =========== the JVM's own: a store with no event tables, under each auto-create setting (measured on Marten)

    private fun eventTables(): Long = dataSource().connection.use { connection ->
        connection.prepareStatement("select count(*) from information_schema.tables where table_schema = ? and table_name in ('mt_events', 'mt_streams')").use {
            it.setString(1, schemaName)
            it.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    @Test
    fun a_query_on_a_store_with_no_event_tables_creates_them_where_the_store_may() {
        for (autoCreate in listOf(AutoCreate.ALL, AutoCreate.CREATE_OR_UPDATE, AutoCreate.CREATE_ONLY)) {
            val store = storeOptions { it.autoCreate(autoCreate) }
            assertEquals(0L, eventTables(), autoCreate.name)

            val answer = page(EventQuery.builder().eventTypeName("a_event"), store)

            assertEquals(0L, answer.totalCount(), autoCreate.name)
            assertTrue(answer.events().isEmpty(), autoCreate.name)
            assertEquals(2L, eventTables(), autoCreate.name)
        }
    }

    @Test
    fun a_query_on_a_store_with_no_event_tables_that_may_create_nothing_fails_over_the_missing_table() {
        val store = storeOptions { it.autoCreate(AutoCreate.NONE) }

        val failure = store.querySession().use { query -> assertThrows(SQLException::class.java) { query.events.queryEvents(EventQuery.all()) } }

        assertEquals("42P01", failure.sqlState)
        assertEquals(0L, eventTables())
    }
}

class EventQueryTests : EventQueryTestsBase("events_query", EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS)

class QuickEventQueryTests : EventQueryTestsBase("events_query_quick", EventAppendMode.QUICK)

/**
 * Every read of events on a store whose events are conjoined by tenant (#44), in the schema `events_read_tenancy`:
 * Marten 10.7.0's two facts on the query by name, and the JVM's own for what Marten's other reads were measured to
 * do (the throwaway console of the node's plan): a stream and a stream's state are the session's tenant's, and a
 * query is the session's tenant's unless it names one.
 *
 * **An event loaded by its id is the session's tenant's too (#47), where Marten 10.7.0 loads anybody's**
 * (`SingleEventQueryHandler` is `where id = ?` and nothing else; JasperFx/marten#6464). The tests of that are the
 * JVM's own.
 *
 * - `EventSourcingTests/Explorer/event_store_explorer_tests.cs`:
 *   `query_events_honours_event_query_tenant_id_on_conjoined_store`.
 * - `TenantPartitionedEventsTests/ReadQuery/read_query_deferred_items.cs`:
 *   `QueryEventsAsync_pages_only_within_the_querying_tenant`, on conjoined tenancy without Marten's partitions.
 */
class EventReadTenancyTests : OneOffConfigurationsContext("events_read_tenancy") {
    private fun conjoined(identity: StreamIdentity = StreamIdentity.AS_GUID): DocumentStore = storeOptions { options ->
        options.events { it.tenancyStyle(TenancyStyle.CONJOINED).streamIdentity(identity) }
    }

    // =========== Marten: event_store_explorer_tests

    @Test
    fun query_events_honours_event_query_tenant_id_on_conjoined_store() {
        val store = conjoined()
        store.lightweightSession("tenant-a").use { a ->
            a.events.startStream(Quest::class.java, UUID.randomUUID(), QuestStarted("Alice"))
            a.events.startStream(Quest::class.java, UUID.randomUUID(), QuestStarted("Amy"))
            a.saveChanges()
        }
        store.lightweightSession("tenant-b").use { b ->
            b.events.startStream(Quest::class.java, UUID.randomUUID(), QuestStarted("Bob"))
            b.saveChanges()
        }

        // The Event Explorer reads across tenants through a session that may use any tenant, then scopes each
        // query with the query's tenant.
        store.querySession(SessionOptions.builder().allowAnyTenant(true).build()).use { session ->
            val tenantA = session.events.queryEvents(EventQuery.builder().tenantId("tenant-a").pageSize(100).build())
            assertEquals(2L, tenantA.totalCount())
            assertTrue(tenantA.events().all { it.tenantId() == "tenant-a" })

            val tenantB = session.events.queryEvents(EventQuery.builder().tenantId("tenant-b").pageSize(100).build())
            assertEquals(1L, tenantB.totalCount())
            assertTrue(tenantB.events().all { it.tenantId() == "tenant-b" })

            // No tenant named: the query keeps the session's own tenancy rather than silently unioning tenants.
            // On this session that is the default tenant, under which nothing was written.
            val defaultTenant = session.events.queryEvents(EventQuery.builder().pageSize(100).build())
            assertEquals(0L, defaultTenant.totalCount())
        }
    }

    // =========== Marten: read_query_deferred_items

    @Test
    fun QueryEventsAsync_pages_only_within_the_querying_tenant() {
        val store = conjoined()
        val alphaStream = UUID.randomUUID()
        val betaStream = UUID.randomUUID()
        store.lightweightSession("alpha").use {
            it.events.startStream(alphaStream, *Array(10) { AEvent() })
            it.saveChanges()
        }
        store.lightweightSession("beta").use {
            it.events.startStream(betaStream, *Array(10) { BEvent() })
            it.saveChanges()
        }

        store.querySession("alpha").use { alpha ->
            val page1 = alpha.events.queryEvents(EventQuery.builder().streamId(alphaStream.toString()).pageSize(5).pageNumber(1).build())
            assertEquals(10L, page1.totalCount())
            assertEquals(5, page1.events().size)
            assertEquals(5, page1.pageSize())

            val page2 = alpha.events.queryEvents(EventQuery.builder().streamId(alphaStream.toString()).pageSize(5).pageNumber(2).build())
            assertEquals(5, page2.events().size)
            assertTrue(page1.events().map { it.id() }.intersect(page2.events().map { it.id() }.toSet()).isEmpty())

            // beta's stream is no stream of alpha's
            assertEquals(0L, alpha.events.queryEvents(EventQuery.builder().streamId(betaStream.toString()).build()).totalCount())
            // and with no filter the store is alpha's ten events
            val all = alpha.events.queryEvents(EventQuery.builder().pageSize(100).build())
            assertEquals(10L, all.totalCount())
            assertTrue(all.events().all { it.tenantId() == "alpha" && it.data() is AEvent })
        }
    }

    // =========== the JVM's own: every read under conjoined tenancy, as Marten 10.7.0 answers it (measured)

    /** One stream id under two tenants: two events of red's, one of blue's. */
    private fun sharedStream(store: DocumentStore): UUID {
        val id = UUID.randomUUID()
        store.lightweightSession("red").use { it.events.startStream(Quest::class.java, id, QuestStarted("red"), MonsterSlayed("r")); it.saveChanges() }
        store.lightweightSession("blue").use { it.events.startStream(Quest::class.java, id, QuestStarted("blue")); it.saveChanges() }
        return id
    }

    @Test
    fun a_stream_and_its_state_are_the_sessions_tenants() {
        val store = conjoined()
        val id = sharedStream(store)

        store.querySession("red").use { red ->
            assertEquals(listOf(1L, 2L), red.events.fetchStream(id).map { it.version() })
            assertEquals(listOf(1L), red.events.fetchStream(id, 1).map { it.version() })
            assertTrue(red.events.fetchStream(id).all { it.tenantId() == "red" })
            assertEquals(2L, red.events.fetchStreamState(id)!!.version())
        }
        store.querySession("blue").use { blue ->
            assertEquals(listOf(1L), blue.events.fetchStream(id).map { it.version() })
            assertEquals("blue", (blue.events.fetchStream(id)[0].data() as QuestStarted).name)
            assertEquals(1L, blue.events.fetchStreamState(id)!!.version())
        }
        store.querySession("green").use { green ->
            assertTrue(green.events.fetchStream(id).isEmpty())
            assertNull(green.events.fetchStreamState(id))
        }
        store.querySession().use { default ->
            assertTrue(default.events.fetchStream(id).isEmpty())
            assertNull(default.events.fetchStreamState(id))
        }
    }

    @Test
    fun a_stream_of_string_keys_and_its_state_are_the_sessions_tenants() {
        val store = conjoined(StreamIdentity.AS_STRING)
        store.lightweightSession("red").use { it.events.startStream("shared", AEvent(), BEvent()); it.saveChanges() }
        store.lightweightSession("blue").use { it.events.startStream("shared", CEvent()); it.saveChanges() }

        store.querySession("red").use { red ->
            assertEquals(2, red.events.fetchStream("shared").size)
            assertEquals(2L, red.events.fetchStreamState("shared")!!.version())
            assertEquals(2L, red.events.queryEvents(EventQuery.builder().streamId("shared").build()).totalCount())
        }
        store.querySession("blue").use { blue ->
            assertEquals(1, blue.events.fetchStream("shared").size)
            assertEquals(1L, blue.events.fetchStreamState("shared")!!.version())
            assertEquals(1L, blue.events.queryEvents(EventQuery.builder().streamId("shared").build()).totalCount())
        }
    }

    // =========== #47: an event by its id is the session's tenant's. Marten 10.7.0 loads anybody's (JasperFx/marten#6464)

    /** The tenants that write here; null is the default tenant, a session opened with no tenant. */
    private val writers: List<String?> = listOf("red", "blue", null)

    /** The sessions that read: of each tenant that wrote, of a tenant nobody wrote as, and of the default tenant. */
    private val readers: List<String?> = listOf("red", "blue", "green", null)

    private fun querySession(store: DocumentStore, tenant: String?): QuerySession =
        if (tenant == null) store.querySession() else store.querySession(tenant)

    private fun documentSession(store: DocumentStore, tenant: String?): DocumentSession =
        if (tenant == null) store.lightweightSession() else store.lightweightSession(tenant)

    /** A query session and a document session of [tenant], one after the other. */
    private fun eachKindOfSession(store: DocumentStore, tenant: String?, read: (String, QuerySession) -> Unit) {
        querySession(store, tenant).use { read("a query session of the tenant $tenant", it) }
        documentSession(store, tenant).use { read("a document session of the tenant $tenant", it) }
    }

    /**
     * One stream id (or key) started by each of [writers] with a `QuestStarted` that carries the writer's name and
     * a `MonsterSlayed`: the id of each writer's first event, by writer.
     */
    private fun oneEventOfEachTenant(store: DocumentStore, identity: StreamIdentity): Map<String?, UUID> {
        val id = UUID.randomUUID()
        val events = LinkedHashMap<String?, UUID>()
        for (writer in writers) {
            documentSession(store, writer).use { session ->
                val name = writer ?: "nobody"
                val start = if (identity == StreamIdentity.AS_GUID) session.events.startStream(id, QuestStarted(name), MonsterSlayed(name))
                else session.events.startStream("shared-$id", QuestStarted(name), MonsterSlayed(name))
                session.saveChanges()
                events[writer] = start.events()[0].id()
            }
        }
        return events
    }

    @ParameterizedTest
    @EnumSource(StreamIdentity::class)
    fun an_event_is_loaded_by_its_id_by_a_session_of_its_tenant_only(identity: StreamIdentity) {
        val store = conjoined(identity)
        val events = oneEventOfEachTenant(store, identity)

        for (reader in readers) eachKindOfSession(store, reader) { session, read ->
            for ((writer, eventId) in events) {
                val what = "$session, the event of the tenant $writer"
                val untyped = read.events.load(eventId)
                val typed = read.events.load(QuestStarted::class.java, eventId)
                if (reader == writer) {
                    assertEquals(eventId, untyped!!.id(), what)
                    assertEquals(writer ?: StorageConstants.DEFAULT_TENANT_ID, untyped.tenantId(), what)
                    assertEquals(writer ?: "nobody", typed!!.data().name, what)
                } else {
                    // as an id that names no event
                    assertNull(untyped, "$what, with no type")
                    assertNull(typed, "$what, with its type")
                }
            }
            assertNull(read.events.load(UUID.randomUUID()), session)
        }

        // a session nested for another tenant reads as that tenant
        store.querySession("red").use { red ->
            val blue = red.forTenant("blue")
            assertEquals("blue", blue.events.load(events.getValue("blue"))!!.tenantId())
            assertNull(blue.events.load(events.getValue("red")))
            assertEquals("red", red.events.load(events.getValue("red"))!!.tenantId())
        }
    }

    @ParameterizedTest
    @EnumSource(StreamIdentity::class)
    fun an_event_loaded_in_a_batch_is_the_sessions_tenants(identity: StreamIdentity) {
        val store = conjoined(identity)
        val events = oneEventOfEachTenant(store, identity)

        for (reader in readers) eachKindOfSession(store, reader) { session, read ->
            val batch = read.createBatchQuery()
            val loaded = events.mapValues { batch.events.load(it.value) }
            val missing = batch.events.load(UUID.randomUUID())
            batch.execute()

            for ((writer, result) in loaded) {
                val what = "$session, the event of the tenant $writer"
                if (reader == writer) assertEquals(events[writer], result.get()!!.id(), what) else assertNull(result.get(), what)
            }
            assertNull(missing.get(), session)
        }
    }

    /** An event keeps the id its application gave it, and nothing makes that id the only one of the store. */
    @Test
    fun two_events_of_one_id_under_two_tenants_are_each_loaded_by_their_own_tenant() {
        val store = conjoined()
        val eventId = UUID.randomUUID()
        for (tenant in listOf("red", "blue")) {
            store.lightweightSession(tenant).use { session ->
                session.events.startStream(UUID.randomUUID(), session.events.buildEvent(QuestStarted(tenant)).id(eventId))
                session.saveChanges()
            }
        }

        for (tenant in listOf("red", "blue")) {
            store.querySession(tenant).use { session ->
                assertEquals(tenant, session.events.load(eventId)!!.tenantId())
                assertEquals(tenant, session.events.load(QuestStarted::class.java, eventId)!!.data().name)
                val batch = session.createBatchQuery()
                val loaded = batch.events.load(eventId)
                batch.execute()
                assertEquals(tenant, loaded.get()!!.tenantId())
            }
        }
        store.querySession().use { assertNull(it.events.load(eventId)) }
    }

    /** The tenant is a value of the session's, and only ever bound: the injection gate's rule, on a hostile tenant id. */
    @Test
    fun the_statement_of_a_load_binds_the_sessions_tenant() {
        val store = conjoined()
        val events = oneEventOfEachTenant(store, StreamIdentity.AS_GUID)
        val red = events.getValue("red")

        store.querySession("red").use { session ->
            sql.clear()
            assertNotNull(session.events.load(red))
            assertNotNull(session.events.load(QuestStarted::class.java, red))
            val batch = session.createBatchQuery()
            val loaded = batch.events.load(red)
            batch.execute()
            assertNotNull(loaded.get())
        }
        val statements = sql.statements()
        assertEquals(3, statements.size, statements.joinToString("\n"))
        for (statement in statements) {
            assertTrue(statement.startsWith("select "), statement)
            assertTrue(statement.endsWith(" as d where d.id = ? and d.tenant_id = ?"), statement)
        }

        for (hostile in listOf("red' or '1'='1", "red'; drop table mt_events; --", "red\" or \"\"=\"", "%", "red\\")) {
            store.querySession(hostile).use { session ->
                sql.clear()
                assertNull(session.events.load(red), "the tenant $hostile is no tenant of the event")
                assertFalse(sql.executedSql().contains(hostile), "a tenant id is never text of the statement")
            }
        }
        store.querySession("red").use { assertNotNull(it.events.load(red)) }
    }

    /** With single tenancy the statement is what it was: `where id = ?` and nothing else, whatever the session's tenant. */
    @Test
    fun with_single_tenancy_a_load_names_the_id_alone() {
        val store = storeOptions { options -> options.events { it.addEventType(QuestStarted::class.java) } }
        val start = store.lightweightSession().use { session ->
            session.events.startStream(UUID.randomUUID(), QuestStarted("single")).also { session.saveChanges() }
        }
        val eventId = start.events()[0].id()

        sql.clear()
        for (reader in readers) eachKindOfSession(store, reader) { session, read ->
            assertEquals(eventId, read.events.load(eventId)!!.id(), session)
            assertEquals("single", read.events.load(QuestStarted::class.java, eventId)!!.data().name, session)
            val batch = read.createBatchQuery()
            val loaded = batch.events.load(eventId)
            batch.execute()
            assertEquals(eventId, loaded.get()!!.id(), session)
        }
        val statements = sql.statements()
        assertEquals(3 * 2 * readers.size, statements.size)
        for (statement in statements) assertTrue(statement.endsWith(" as d where d.id = ?"), statement)
    }

    @Test
    fun the_reads_of_a_batch_are_the_sessions_tenants_too() {
        val store = conjoined()
        val id = sharedStream(store)
        val redEvent = store.querySession("red").use { it.events.fetchStream(id)[0] }
        val blueEvent = store.querySession("blue").use { it.events.fetchStream(id)[0] }

        store.querySession("blue").use { blue ->
            val batch = blue.createBatchQuery()
            val events = batch.events.fetchStream(id)
            val state = batch.events.fetchStreamState(id)
            val reds = batch.events.load(redEvent.id())
            val own = batch.events.load(blueEvent.id())
            batch.execute()

            assertEquals(1, events.get().size)
            assertEquals("blue", events.get()[0].tenantId())
            assertEquals(1L, state.get()!!.version())
            assertNull(reds.get(), "red's event is no event of blue's (#47)")
            assertEquals("blue", own.get()!!.tenantId())
        }
    }

    @Test
    fun a_query_is_the_sessions_tenants_unless_it_names_one() {
        val store = conjoined()
        val id = sharedStream(store)

        store.querySession("red").use { red ->
            val own = red.events.queryEvents(EventQuery.all())
            assertEquals(2L, own.totalCount())
            assertTrue(own.events().all { it.tenantId() == "red" })

            // a tenant the query names replaces the session's
            val blues = red.events.queryEvents(EventQuery.builder().tenantId("blue").build())
            assertEquals(1L, blues.totalCount())
            assertEquals("blue", blues.events().single().tenantId())
            assertEquals(1L, red.events.queryEvents(EventQuery.builder().tenantId("blue").streamId(id.toString()).build()).totalCount())
            assertEquals(0L, red.events.queryEvents(EventQuery.builder().tenantId("green").build()).totalCount())
        }
    }

    @Test
    fun the_statements_under_conjoined_tenancy_are_martens() {
        val store = conjoined()
        sharedStream(store)

        store.querySession("red").use { red ->
            red.events.queryEvents(EventQuery.all())
            sql.clear()
            red.events.queryEvents(EventQuery.builder().eventTypeName("quest_started").build())
            red.events.queryEvents(EventQuery.builder().eventTypeName("quest_started").tenantId("blue").build())
        }

        val statements = sql.statements()
        assertEquals(2, statements.size)
        // the session's tenant after Marten's other filters
        assertTrue(statements[0].contains(" as d where d.type = ? and d.is_archived = FALSE and d.tenant_id = ?;"), statements[0])
        assertTrue(statements[0].contains(" as d where d.type = ? and d.is_archived = FALSE and d.tenant_id = ? order by d.seq_id OFFSET ? LIMIT ?"), statements[0])
        // a named tenant first, and no filter on the session's
        assertTrue(statements[1].contains(" as d where tenant_id = ANY(?) and d.type = ? and d.is_archived = FALSE;"), statements[1])
        assertTrue(statements[1].contains(" as d where tenant_id = ANY(?) and d.type = ? and d.is_archived = FALSE order by d.seq_id OFFSET ? LIMIT ?"), statements[1])
    }
}

/**
 * What a query of events sends, counted on the wire (#44), over ONE connection, in the schema
 * `events_query_round_trips`: one round trip for the count and the page together, where Marten 10.7.0 sends two
 * commands (measured), and a read-committed session holds no connection afterwards.
 */
class EventQueryRoundTripTests : StoreContext<EventQueryRoundTripsFixture>(EventQueryRoundTripsFixture::class.java) {
    private fun oneRoundTrip(what: String, work: () -> Unit) {
        WireCounter().use { wire ->
            work()
            assertEquals(1, wire.roundTrips(), what + ":\n" + wire.messages().joinToString("\n"))
        }
    }

    private fun seeded(): UUID = UUID.randomUUID().also { id ->
        store.lightweightSession().use {
            it.correlationId = "corr"
            it.lastModifiedBy = "helen"
            it.events.startStream(Quest::class.java, id, QuestStarted("Away"), MonsterSlayed("Troll"), AEvent())
            it.saveChanges()
        }
    }

    @Test
    fun a_query_is_one_round_trip_whatever_its_filters() {
        val id = seeded()
        store.querySession().use { query ->
            val before = fixture.connection.checkouts()
            lateinit var all: PagedEvents
            oneRoundTrip("no filter") { all = query.events.queryEvents(EventQuery.all()) }
            assertTrue(all.totalCount() >= 3)
            oneRoundTrip("a stream") { assertEquals(3L, query.events.queryEvents(EventQuery.builder().streamId(id.toString()).build()).totalCount()) }
            oneRoundTrip("every filter") {
                val everything = EventQuery.builder().streamId(id.toString()).eventTypeName("quest_started").eventTypeNames("a_event")
                    .correlationId("corr").causationId("none").userName("helen").tenantId("*DEFAULT*")
                    .timestampFrom(Instant.EPOCH).timestampTo(Instant.now().plus(1, ChronoUnit.DAYS)).sequenceFloor(1L).sequenceCeiling(Long.MAX_VALUE)
                    .pageNumber(2).pageSize(1).build()
                assertEquals(0L, query.events.queryEvents(everything).totalCount())
            }
            oneRoundTrip("a page past the end") { assertTrue(query.events.queryEvents(EventQuery.builder().pageNumber(999).build()).events().isEmpty()) }
            oneRoundTrip("nothing matches") { assertEquals(0L, query.events.queryEvents(EventQuery.builder().eventTypeName("nope").build()).totalCount()) }

            assertEquals(5, query.requestCount)
            // each query took the connection and gave it back
            assertEquals(before + 5, fixture.connection.checkouts())
        }
    }

    @Test
    fun a_query_on_a_document_session_is_one_round_trip_and_leaves_its_work_alone() {
        val id = seeded()
        store.lightweightSession().use { session ->
            session.events.append(id, BEvent())
            oneRoundTrip("a stream") { assertEquals(3L, session.events.queryEvents(EventQuery.builder().streamId(id.toString()).build()).totalCount()) }
            assertEquals(1, session.requestCount)
            assertTrue(session.pendingChanges.hasOutstandingWork())
        }
    }

    @Test
    fun a_stream_filter_of_the_other_identity_and_a_refused_query_send_nothing() {
        seeded()
        store.querySession().use { query ->
            WireCounter().use { wire ->
                assertEquals(0L, query.events.queryEvents(EventQuery.builder().streamId("a-key").build()).totalCount())
                assertThrows(IllegalArgumentException::class.java) { query.events.queryEvents(EventQuery.builder().pageSize(-5).build()) }
                assertEquals(0, wire.roundTrips(), wire.messages().joinToString("\n"))
            }
            assertEquals(0, query.requestCount)
        }
    }
}

class EventQueryRoundTripsFixture : StoreFixture("events_query_round_trips") {
    /** The one connection every session of the fixture's store works on. */
    val connection = SingleConnectionDataSource()

    override fun dataSource(): DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.enableAllMetadata()
            it.addEventTypes(listOf(QuestStarted::class.java, MonsterSlayed::class.java, AEvent::class.java, BEvent::class.java))
        }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
        // the store's first use of the events checks their schema, on a connection of its own
        store.lightweightSession().use { it.events.startStream(UUID.randomUUID(), AEvent()); it.saveChanges() }
    }
}

/**
 * What a load of one event sends under conjoined tenancy, counted on the wire (#47), over ONE connection, in the
 * schemas `events_read_tenancy_round_trips` (Guid ids) and `events_read_tenancy_round_trips_keyed` (string keys):
 * the tenant filter is part of the one statement, so a load is one round trip whether the event is the session's
 * tenant's or not, and a batch of loads is one.
 */
abstract class EventReadTenancyRoundTripTestsBase<F : EventReadTenancyRoundTripsFixtureBase>(fixtureType: Class<F>) : StoreContext<F>(fixtureType) {
    private fun oneRoundTrip(what: String, work: () -> Unit) {
        WireCounter().use { wire ->
            work()
            assertEquals(1, wire.roundTrips(), what + ":\n" + wire.messages().joinToString("\n"))
        }
    }

    /** One event of red's and one of blue's, in streams of one id (or key). */
    private fun stored(): Pair<UUID, UUID> {
        val id = UUID.randomUUID()
        val ids = listOf("red", "blue").map { tenant ->
            store.lightweightSession(tenant).use { session ->
                val start = if (fixture.identity == StreamIdentity.AS_GUID) session.events.startStream(id, QuestStarted(tenant), AEvent())
                else session.events.startStream("shared-$id", QuestStarted(tenant), AEvent())
                session.saveChanges()
                start.events()[0].id()
            }
        }
        return ids[0] to ids[1]
    }

    @Test
    fun a_load_is_one_round_trip_whoever_the_event_belongs_to() {
        val (red, blue) = stored()
        store.querySession("red").use { query ->
            val before = fixture.connection.checkouts()
            oneRoundTrip("the tenant's own event") { assertEquals("red", query.events.load(red)!!.tenantId()) }
            oneRoundTrip("the tenant's own event, of a type") { assertEquals("red", query.events.load(QuestStarted::class.java, red)!!.data().name) }
            oneRoundTrip("another tenant's event") { assertNull(query.events.load(blue)) }
            oneRoundTrip("another tenant's event, of a type") { assertNull(query.events.load(QuestStarted::class.java, blue)) }
            oneRoundTrip("an event that is not stored") { assertNull(query.events.load(UUID.randomUUID())) }
            assertEquals(5, query.requestCount)
            // each load took the connection and gave it back
            assertEquals(before + 5, fixture.connection.checkouts())
        }
        store.lightweightSession().use { default ->
            oneRoundTrip("the default tenant's session, a document session") { assertNull(default.events.load(red)) }
            assertEquals(1, default.requestCount)
            assertFalse(default.pendingChanges.hasOutstandingWork())
        }
    }

    @Test
    fun a_batch_of_loads_is_one_round_trip() {
        val (red, blue) = stored()
        store.querySession("blue").use { query ->
            val batch = query.createBatchQuery()
            val own = batch.events.load(blue)
            val reds = batch.events.load(red)
            val missing = batch.events.load(UUID.randomUUID())
            oneRoundTrip("three loads in one batch") { batch.execute() }
            assertEquals(1, query.requestCount)
            assertEquals("blue", own.get()!!.tenantId())
            assertNull(reds.get())
            assertNull(missing.get())
        }
    }
}

class EventReadTenancyRoundTripTests : EventReadTenancyRoundTripTestsBase<EventReadTenancyRoundTripsFixture>(EventReadTenancyRoundTripsFixture::class.java)

class KeyedEventReadTenancyRoundTripTests :
    EventReadTenancyRoundTripTestsBase<KeyedEventReadTenancyRoundTripsFixture>(KeyedEventReadTenancyRoundTripsFixture::class.java)

abstract class EventReadTenancyRoundTripsFixtureBase(schema: String, val identity: StreamIdentity) : StoreFixture(schema) {
    /** The one connection every session of the fixture's store works on. */
    val connection = SingleConnectionDataSource()

    override fun dataSource(): DataSource = connection

    override fun configure(options: StoreOptions.Builder) {
        options.events {
            it.tenancyStyle(TenancyStyle.CONJOINED).streamIdentity(identity)
            it.addEventTypes(listOf(QuestStarted::class.java, AEvent::class.java))
        }
    }

    override fun initialize(store: DocumentStore) {
        TestSchemas.drop(TestDataSource(), schemaName)
        store.storage.applyAllConfiguredChangesToDatabase()
        // the store's first use of the events checks their schema, on a connection of its own
        store.lightweightSession().use {
            if (identity == StreamIdentity.AS_GUID) it.events.startStream(UUID.randomUUID(), AEvent()) else it.events.startStream("warm-up", AEvent())
            it.saveChanges()
        }
    }
}

class EventReadTenancyRoundTripsFixture : EventReadTenancyRoundTripsFixtureBase("events_read_tenancy_round_trips", StreamIdentity.AS_GUID)

class KeyedEventReadTenancyRoundTripsFixture : EventReadTenancyRoundTripsFixtureBase("events_read_tenancy_round_trips_keyed", StreamIdentity.AS_STRING)
