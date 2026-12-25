package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.PagedEvents
import net.jasperfx.marten.compliance.fixture.ComplianceEventQueryFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID

// ---- Event query events ----

data class CargoLoaded(val cargo: String = "")

data class CargoInspected(val inspector: String = "")

data class CargoUnloaded(val port: String = "")

/**
 * A query over the events of every stream by a criteria object (`queryEvents(EventQuery)`): JasperFx.Events.ComplianceTests'
 * `Suites/EventQueryCompliance.cs` at JasperFx 3.35.0, less the facts on its tag filters, which join with the tags.
 *
 * Every fact asserts the exact members and the total of its answer, the assertions that fail against a filter a
 * store silently drops, never that the call succeeded. A fact that names a window takes its bounds from the store's
 * own read-back, so the bounds carry the precision the store keeps.
 *
 * `filters_by_causation_id` sets the session's causation id directly: the C# fact starts an ambient `Activity` to
 * do it, which the JVM has no twin of.
 */
class EventQueryCompliance : EventStoreComplianceSuite<ComplianceEventQueryFixture>(ComplianceEventQueryFixture::class.java) {
    private fun query(query: EventQuery.Builder): PagedEvents = openSession().events.queryEvents(query.build())

    private fun queryAll(): PagedEvents = query(EventQuery.builder().pageSize(1000))

    private fun wide(): EventQuery.Builder = EventQuery.builder().pageSize(1000)

    private fun append(streamId: UUID, vararg events: Any) {
        openSession().use { session ->
            session.events.append(streamId, *events)
            session.saveChanges()
        }
    }

    private inline fun <reified T : Any> eventTypeNameFor(): String = store.events.registry.eventMappingFor(T::class.java).eventTypeName()

    private fun sequences(events: List<EventEnvelope<*>>): List<Long> = events.map { it.sequence() }

    private fun pause(millis: Long) = Thread.sleep(Duration.ofMillis(millis))

    /**
     * Five events over two streams, one save each, interleaved, so the store-global sequence order alternates
     * between the streams. Returns the two stream ids.
     */
    private fun seedInterleaved(): Pair<UUID, UUID> {
        val streamOne = UUID.randomUUID()
        val streamTwo = UUID.randomUUID()

        append(streamOne, CargoLoaded("grain"))
        append(streamTwo, CargoLoaded("coal"))
        append(streamOne, CargoInspected("alice"))
        append(streamTwo, CargoInspected("bob"))
        append(streamOne, CargoUnloaded("Lisbon"))

        return streamOne to streamTwo
    }

    /**
     * Three saves separated by real wall-clock gaps, read back through the store so the returned timestamps carry
     * the store's own precision. Order: [0] Loaded (batch 1), [1] Inspected and [2] Loaded (batch 2, one save),
     * [3] Unloaded (batch 3). The type overlap across batches is the point: a timestamp window and a type filter
     * each exclude something the other keeps.
     */
    private fun seedTimedBatches(): List<EventEnvelope<*>> {
        val streamId = UUID.randomUUID()

        append(streamId, CargoLoaded("one"))
        pause(40)
        append(streamId, CargoInspected("two-a"), CargoLoaded("two-b"))
        pause(40)
        append(streamId, CargoUnloaded("three"))

        val all = queryAll()
        assertEquals(4, all.events().size)
        return all.events()
    }

    @Test
    fun results_are_ordered_by_sequence_ascending_across_streams() {
        val (streamOne, streamTwo) = seedInterleaved()

        val result = queryAll()

        assertEquals(5, result.events().size)

        // Strictly ascending, so the ordering is total and by the store-global sequence.
        assertEquals(sequences(result.events()).sorted(), sequences(result.events()))
        assertEquals(5, sequences(result.events()).distinct().size)

        // The seed interleaved the two streams save by save, so a sequence-ascending result alternates between
        // them. A result grouped by stream (or ordered per stream) fails here.
        assertEquals(listOf(streamOne, streamTwo, streamOne, streamTwo, streamOne), result.events().map { it.streamId() })
    }

    @Test
    fun paging_walks_the_sequence_ordering_and_reports_the_total() {
        seedInterleaved()

        val all = queryAll()
        assertEquals(5, all.events().size)

        val pages = (1..3).map { pageNumber -> query(EventQuery.builder().pageNumber(pageNumber).pageSize(2)) }

        for (page in pages) {
            // The total is the match count across every page, identical on each of them.
            assertEquals(5, page.totalCount())
            assertEquals(2, page.pageSize())
        }

        assertEquals(1, pages[0].pageNumber())
        assertEquals(2, pages[1].pageNumber())
        assertEquals(3, pages[2].pageNumber())

        assertEquals(2, pages[0].events().size)
        assertEquals(2, pages[1].events().size)
        assertEquals(1, pages[2].events().size)

        // The pages, concatenated, are exactly the unpaged result: disjoint, complete, and in the same
        // sequence-ascending order.
        assertEquals(sequences(all.events()), pages.flatMap { sequences(it.events()) })
    }

    @Test
    fun filters_by_a_single_event_type_name() {
        seedInterleaved()

        val result = query(wide().eventTypeName(eventTypeNameFor<CargoInspected>()))

        // Fewer than the five seeded events, so the filter demonstrably filtered.
        assertEquals(2, result.totalCount())
        assertEquals(2, result.events().size)
        assertTrue(result.events().all { it.data() is CargoInspected })
    }

    @Test
    fun filters_by_multiple_event_type_names() {
        seedInterleaved()

        val result = query(wide().eventTypeNames(eventTypeNameFor<CargoLoaded>(), eventTypeNameFor<CargoUnloaded>()))

        assertEquals(3, result.totalCount())
        assertEquals(3, result.events().size)
        assertTrue(result.events().all { it.data() is CargoLoaded || it.data() is CargoUnloaded })
        assertTrue(result.events().any { it.data() is CargoUnloaded })
    }

    @Test
    fun the_single_event_type_name_unions_into_the_list() {
        seedInterleaved()

        val result = query(wide().eventTypeName(eventTypeNameFor<CargoLoaded>()).eventTypeNames(eventTypeNameFor<CargoUnloaded>()))

        // Union, not intersection (no event is two types at once) and not either-one-wins: both Loaded and
        // Unloaded events return, Inspected does not.
        assertEquals(3, result.totalCount())
        assertTrue(result.events().any { it.data() is CargoLoaded })
        assertTrue(result.events().any { it.data() is CargoUnloaded })
        assertTrue(result.events().none { it.data() is CargoInspected })
    }

    @Test
    fun filters_by_stream_id() {
        val (streamOne, _) = seedInterleaved()

        val result = query(wide().streamId(streamOne.toString()))

        assertEquals(3, result.totalCount())
        assertEquals(3, result.events().size)
        assertTrue(result.events().all { it.streamId() == streamOne })
    }

    @Test
    fun filters_by_correlation_id() {
        val matching = "corr-" + UUID.randomUUID().toString().replace("-", "")
        val other = "corr-" + UUID.randomUUID().toString().replace("-", "")

        openSession().use { session ->
            session.correlationId = matching
            session.events.append(UUID.randomUUID(), CargoLoaded("grain"), CargoInspected("alice"))
            session.saveChanges()
        }

        openSession().use { session ->
            session.correlationId = other
            session.events.append(UUID.randomUUID(), CargoLoaded("coal"))
            session.saveChanges()
        }

        val result = query(wide().correlationId(matching))

        assertEquals(2, result.totalCount())
        assertEquals(2, result.events().size)
        assertTrue(result.events().all { it.correlationId() == matching })
    }

    @Test
    fun filters_by_causation_id() {
        val matching = "cause-" + UUID.randomUUID().toString().replace("-", "")

        openSession().use { session ->
            session.causationId = matching
            session.events.append(UUID.randomUUID(), CargoLoaded("grain"), CargoInspected("alice"))
            session.saveChanges()
        }

        // Appended by a session with another causation id (or none), so it carries a different one.
        append(UUID.randomUUID(), CargoLoaded("coal"))

        val result = query(wide().causationId(matching))

        assertEquals(2, result.totalCount())
        assertEquals(2, result.events().size)
        assertTrue(result.events().all { it.causationId() == matching })
    }

    @Test
    fun filters_by_user_name() {
        openSession().use { session ->
            session.lastModifiedBy = "helen"
            session.events.append(UUID.randomUUID(), CargoLoaded("grain"), CargoInspected("alice"))
            session.saveChanges()
        }

        openSession().use { session ->
            session.lastModifiedBy = "greta"
            session.events.append(UUID.randomUUID(), CargoLoaded("coal"))
            session.saveChanges()
        }

        val result = query(wide().userName("helen"))

        assertEquals(2, result.totalCount())
        assertEquals(2, result.events().size)
        assertTrue(result.events().all { it.userName() == "helen" })
    }

    @Test
    fun timestamp_window_is_inclusive_and_filters() {
        val streamId = UUID.randomUUID()

        // Three saves separated by real wall-clock gaps, so the middle save's timestamps are strictly between its
        // neighbors'.
        append(streamId, CargoLoaded("grain"))
        pause(30)
        append(streamId, CargoInspected("alice"), CargoInspected("carol"))
        pause(30)
        append(streamId, CargoUnloaded("Lisbon"))

        // The window bounds come from the store's own read-back, so whatever precision the store persists at is
        // the precision the bounds carry, and because both bounds equal actual event timestamps, an exclusive
        // comparison on either end loses an event and fails.
        val all = queryAll()
        assertEquals(4, all.events().size)
        val middle = all.events().subList(1, 3)

        val result = query(wide().timestampFrom(middle[0].timestamp()).timestampTo(middle[1].timestamp()))

        assertEquals(2, result.totalCount())
        assertEquals(sequences(middle), sequences(result.events()))
        assertTrue(result.events().all { it.data() is CargoInspected })
    }

    @Test
    fun sequence_window_is_inclusive_and_filters() {
        seedInterleaved()

        val all = queryAll()
        assertEquals(5, all.events().size)
        val sequences = sequences(all.events())

        val result = query(wide().sequenceFloor(sequences[1]).sequenceCeiling(sequences[3]))

        // Both bounds are actual event sequences, so an exclusive comparison on either end drops an endpoint event
        // and fails the exact-membership assertion.
        assertEquals(3, result.totalCount())
        assertEquals(sequences.subList(1, 4), sequences(result.events()))
    }

    // ---- filter permutations ----
    //
    // Real queries combine filters, and every combination is a fresh chance for one store to AND-compose where
    // another intersects wrongly or drops a filter under the presence of a second.

    @Test
    fun filters_by_event_type_and_stream_together() {
        val (streamOne, _) = seedInterleaved()

        // Decoys in both directions: streamOne holds a non-Loaded event, streamTwo holds a Loaded.
        val result = query(wide().eventTypeName(eventTypeNameFor<CargoLoaded>()).streamId(streamOne.toString()))

        assertEquals(1, result.totalCount())
        assertEquals("grain", (result.events().single().data() as CargoLoaded).cargo)
    }

    @Test
    fun filters_by_event_type_and_timestamp_window_together() {
        val timed = seedTimedBatches()

        // The window admits batch 2 only; the type filter then drops its Inspected event. The Loaded event of
        // batch 1 is the trap for a store that applies the type filter and drops the window.
        val result = query(
            wide().eventTypeName(eventTypeNameFor<CargoLoaded>()).timestampFrom(timed[1].timestamp()).timestampTo(timed[2].timestamp()),
        )

        assertEquals(1, result.totalCount())
        assertEquals(timed[2].sequence(), result.events().single().sequence())
    }

    @Test
    fun filters_by_event_type_and_sequence_window_together() {
        seedInterleaved()

        val sequences = sequences(queryAll().events())

        // Window admits positions 1..3 (Loaded, Inspected, Inspected); the type filter keeps the two Inspected
        // events. The Inspected at position 2 and 3 both survive, nothing else.
        val result = query(
            wide().eventTypeName(eventTypeNameFor<CargoInspected>()).sequenceFloor(sequences[1]).sequenceCeiling(sequences[3]),
        )

        assertEquals(2, result.totalCount())
        assertEquals(listOf(sequences[2], sequences[3]), sequences(result.events()))
    }

    @Test
    fun filters_by_stream_and_sequence_window_together() {
        val (streamOne, _) = seedInterleaved()

        val sequences = sequences(queryAll().events())

        // The window spans positions 1..4; streamOne owns positions 2 and 4 of that span. Its position-0 event is
        // the trap for a dropped window; streamTwo's in-window events are the trap for a dropped stream filter.
        val result = query(wide().streamId(streamOne.toString()).sequenceFloor(sequences[1]).sequenceCeiling(sequences[4]))

        assertEquals(2, result.totalCount())
        assertEquals(listOf(sequences[2], sequences[4]), sequences(result.events()))
    }

    @Test
    fun filters_by_correlation_id_and_event_type_together() {
        val matching = "corr-" + UUID.randomUUID().toString().replace("-", "")

        openSession().use { session ->
            session.correlationId = matching
            session.events.append(UUID.randomUUID(), CargoLoaded("grain"), CargoInspected("alice"))
            session.saveChanges()
        }

        // Same type as the expected match, wrong correlation: the trap for a dropped correlation filter; the
        // matching session's Inspected event is the trap for a dropped type filter.
        append(UUID.randomUUID(), CargoLoaded("coal"))

        val result = query(wide().correlationId(matching).eventTypeName(eventTypeNameFor<CargoLoaded>()))

        assertEquals(1, result.totalCount())
        assertEquals("grain", (result.events().single().data() as CargoLoaded).cargo)
    }

    @Test
    fun filters_by_correlation_id_and_timestamp_window_together() {
        val matching = "corr-" + UUID.randomUUID().toString().replace("-", "")
        val other = "corr-" + UUID.randomUUID().toString().replace("-", "")

        fun appendWithCorrelation(correlationId: String, event: Any) {
            openSession().use { session ->
                session.correlationId = correlationId
                session.events.append(UUID.randomUUID(), event)
                session.saveChanges()
            }
        }

        appendWithCorrelation(matching, CargoLoaded("early"))
        pause(40)
        appendWithCorrelation(matching, CargoInspected("late"))
        appendWithCorrelation(other, CargoLoaded("late-other"))

        val all = queryAll()
        assertEquals(3, all.events().size)

        // The window admits the two late events; the correlation filter keeps one of them. The early matching
        // event is the trap for a dropped window, the late other-correlation event for a dropped correlation
        // filter.
        val result = query(
            wide().correlationId(matching).timestampFrom(all.events()[1].timestamp()).timestampTo(all.events()[2].timestamp()),
        )

        assertEquals(1, result.totalCount())
        assertEquals(all.events()[1].sequence(), result.events().single().sequence())
    }

    @Test
    fun filters_by_user_name_and_event_type_together() {
        openSession().use { session ->
            session.lastModifiedBy = "helen"
            session.events.append(UUID.randomUUID(), CargoLoaded("grain"), CargoInspected("alice"))
            session.saveChanges()
        }

        openSession().use { session ->
            session.lastModifiedBy = "greta"
            session.events.append(UUID.randomUUID(), CargoLoaded("coal"))
            session.saveChanges()
        }

        val result = query(wide().userName("helen").eventTypeName(eventTypeNameFor<CargoLoaded>()))

        assertEquals(1, result.totalCount())
        assertEquals("grain", (result.events().single().data() as CargoLoaded).cargo)
    }

    @Test
    fun filters_by_multiple_event_types_and_stream_together() {
        val (streamOne, _) = seedInterleaved()

        // streamTwo's Loaded is the trap for a dropped stream filter, streamOne's Inspected for a dropped type
        // list.
        val result = query(
            wide().eventTypeNames(eventTypeNameFor<CargoLoaded>(), eventTypeNameFor<CargoUnloaded>()).streamId(streamOne.toString()),
        )

        assertEquals(2, result.totalCount())
        assertTrue(result.events().any { it.data() is CargoLoaded })
        assertTrue(result.events().any { it.data() is CargoUnloaded })
    }

    /**
     * Three filters whose pairwise intersections all differ from the three-way one, so a store that applies any
     * two and drops the third fails on membership.
     */
    @Test
    fun type_and_both_windows_intersect_as_and() {
        val timed = seedTimedBatches()

        val result = query(
            wide().eventTypeName(eventTypeNameFor<CargoLoaded>())
                // Batches 2 and 3...
                .timestampFrom(timed[1].timestamp()).timestampTo(timed[3].timestamp())
                // ...intersected with batches 1 and 2...
                .sequenceFloor(timed[0].sequence()).sequenceCeiling(timed[2].sequence()),
            // ...is batch 2, whose Loaded event is [2].
        )

        assertEquals(1, result.totalCount())
        assertEquals(timed[2].sequence(), result.events().single().sequence())
    }

    // ---- window edge permutations ----

    @Test
    fun timestamp_from_alone_is_a_half_open_window() {
        val timed = seedTimedBatches()

        val result = query(wide().timestampFrom(timed[1].timestamp()))

        assertEquals(3, result.totalCount())
        assertEquals(sequences(timed.drop(1)), sequences(result.events()))
    }

    @Test
    fun timestamp_to_alone_is_a_half_open_window() {
        val timed = seedTimedBatches()

        val result = query(wide().timestampTo(timed[2].timestamp()))

        assertEquals(3, result.totalCount())
        assertEquals(sequences(timed.take(3)), sequences(result.events()))
    }

    @Test
    fun sequence_floor_alone_is_a_half_open_window() {
        seedInterleaved()

        val sequences = sequences(queryAll().events())

        val result = query(wide().sequenceFloor(sequences[2]))

        assertEquals(3, result.totalCount())
        assertEquals(sequences.drop(2), sequences(result.events()))
    }

    @Test
    fun sequence_ceiling_alone_is_a_half_open_window() {
        seedInterleaved()

        val sequences = sequences(queryAll().events())

        val result = query(wide().sequenceCeiling(sequences[2]))

        assertEquals(3, result.totalCount())
        assertEquals(sequences.take(3), sequences(result.events()))
    }

    @Test
    fun a_sequence_window_of_one_sequence_returns_exactly_that_event() {
        seedInterleaved()

        val target = queryAll().events()[2]

        val result = query(wide().sequenceFloor(target.sequence()).sequenceCeiling(target.sequence()))

        // Fails on either exclusive end: an exclusive floor or ceiling makes this empty.
        assertEquals(1, result.totalCount())
        assertEquals(target.sequence(), result.events().single().sequence())
    }

    @Test
    fun a_timestamp_window_of_one_instant_returns_exactly_the_events_at_it() {
        val timed = seedTimedBatches()

        // Batch 3 is a single event separated from its neighbors by real wall-clock gaps, so its read-back
        // timestamp identifies it alone at the store's own precision.
        val target = timed[3]

        val result = query(wide().timestampFrom(target.timestamp()).timestampTo(target.timestamp()))

        assertEquals(1, result.totalCount())
        assertEquals(target.sequence(), result.events().single().sequence())
    }

    /**
     * Inclusive-boundary proof at both extremes of the store: windows pinned to the first and last events return
     * everything. A store excluding either end loses exactly one event here.
     */
    @Test
    fun windows_pinned_to_the_first_and_last_events_are_inclusive_at_both_extremes() {
        seedInterleaved()

        val all = queryAll()
        val sequences = sequences(all.events())

        val bySequence = query(wide().sequenceFloor(sequences.first()).sequenceCeiling(sequences.last()))
        assertEquals(5, bySequence.totalCount())
        assertEquals(sequences, sequences(bySequence.events()))

        val byTimestamp = query(wide().timestampFrom(all.events().first().timestamp()).timestampTo(all.events().last().timestamp()))
        assertEquals(5, byTimestamp.totalCount())
        assertEquals(sequences, sequences(byTimestamp.events()))
    }

    @Test
    fun a_window_matching_nothing_is_an_empty_answer_not_an_error() {
        seedInterleaved()

        val maxSequence = queryAll().events().last().sequence()

        val bySequence = query(wide().sequenceFloor(maxSequence + 1000).sequenceCeiling(maxSequence + 2000))
        assertEquals(0, bySequence.totalCount())
        assertTrue(bySequence.events().isEmpty())

        val byTimestamp = query(wide().timestampFrom(Instant.now().plus(Duration.ofDays(3650))))
        assertEquals(0, byTimestamp.totalCount())
        assertTrue(byTimestamp.events().isEmpty())
    }

    /**
     * The documented contract on `EventQuery`: an inverted window is a well-formed range that contains nothing, an
     * empty page, never an error.
     */
    @Test
    fun an_inverted_window_matches_nothing_by_contract() {
        seedInterleaved()

        val all = queryAll()

        val bySequence = query(wide().sequenceFloor(all.events().last().sequence()).sequenceCeiling(all.events().first().sequence()))
        assertEquals(0, bySequence.totalCount())
        assertTrue(bySequence.events().isEmpty())

        val byTimestamp = query(
            wide().timestampFrom(all.events().last().timestamp()!!.plus(Duration.ofDays(1))).timestampTo(all.events().first().timestamp()),
        )
        assertEquals(0, byTimestamp.totalCount())
        assertTrue(byTimestamp.events().isEmpty())
    }

    // ---- paging and filtering ----

    /**
     * Paging applies to the FILTERED, sequence-ordered result: pages are disjoint, complete and ordered across
     * page boundaries, the total is the filtered total on every page, the last page is short, and a page past the
     * end is empty with the total intact.
     */
    @Test
    fun paging_composes_with_filtering() {
        // Seven Inspected events interleaved with three Loaded, across streams, one save each, so the Inspected
        // sequences are non-contiguous and a store paging BEFORE filtering produces short or bleeding pages.
        for (i in 0 until 10) {
            val event: Any = if (i % 3 == 2) CargoLoaded("noise-$i") else CargoInspected("match-$i")
            append(UUID.randomUUID(), event)
        }

        val unpaged = query(wide().eventTypeName(eventTypeNameFor<CargoInspected>()))
        assertEquals(7, unpaged.totalCount())

        val pages = (1..3).map { pageNumber ->
            query(EventQuery.builder().eventTypeName(eventTypeNameFor<CargoInspected>()).pageNumber(pageNumber).pageSize(3))
        }

        for (page in pages) {
            assertEquals(7, page.totalCount())
            assertTrue(page.events().all { it.data() is CargoInspected })
        }

        assertEquals(3, pages[0].events().size)
        assertEquals(3, pages[1].events().size)
        assertEquals(1, pages[2].events().size)

        assertEquals(sequences(unpaged.events()), pages.flatMap { sequences(it.events()) })

        val pastTheEnd = query(EventQuery.builder().eventTypeName(eventTypeNameFor<CargoInspected>()).pageNumber(10).pageSize(3))

        // An empty page, but a truthful total: a consumer walking pages needs the count to know it overshot rather
        // than that nothing matched.
        assertTrue(pastTheEnd.events().isEmpty())
        assertEquals(7, pastTheEnd.totalCount())
    }

    // ---- multi-type permutations ----

    @Test
    fun an_unknown_event_type_name_unions_quietly_with_known_ones() {
        seedInterleaved()

        val result = query(wide().eventTypeNames(eventTypeNameFor<CargoLoaded>(), "no_such_event_type"))

        // The unknown name contributes nothing; it is not an error and it must not damage the half of the union
        // that matches.
        assertEquals(2, result.totalCount())
        assertTrue(result.events().all { it.data() is CargoLoaded })
    }

    @Test
    fun duplicate_event_type_names_do_not_double_count() {
        seedInterleaved()

        val result = query(wide().eventTypeNames(eventTypeNameFor<CargoInspected>(), eventTypeNameFor<CargoInspected>()))

        // Two spellings of one condition: the same two events, once each. A UNION ALL shape (or a doubled join)
        // reads back four and fails both assertions.
        assertEquals(2, result.totalCount())
        assertEquals(2, sequences(result.events()).distinct().size)
    }

    @Test
    fun a_single_name_overlapping_the_list_dedupes() {
        seedInterleaved()

        val result = query(
            wide().eventTypeName(eventTypeNameFor<CargoLoaded>())
                .eventTypeNames(eventTypeNameFor<CargoLoaded>(), eventTypeNameFor<CargoUnloaded>()),
        )

        // The union of {Loaded} and {Loaded, Unloaded} is three events, with the two Loaded events appearing once
        // each.
        assertEquals(3, result.totalCount())
        assertEquals(2, result.events().count { it.data() is CargoLoaded })
        assertEquals(1, result.events().count { it.data() is CargoUnloaded })
    }
}
