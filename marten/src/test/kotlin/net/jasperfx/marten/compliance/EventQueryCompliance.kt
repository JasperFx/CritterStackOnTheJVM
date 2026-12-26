package net.jasperfx.marten.compliance

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventQuery
import net.jasperfx.events.PagedEvents
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.marten.compliance.fixture.ComplianceEventQueryFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant
import java.util.UUID

// ---- Event query events ----

data class CargoLoaded(val cargo: String = "")

data class CargoInspected(val inspector: String = "")

data class CargoUnloaded(val port: String = "")

/** The suite's Guid-valued tag, registered under the table suffix `manifest`. */
data class ManifestId(val value: UUID)

/** A second, string-valued tag, so that the AND across the entries of `tagValues` can be tested. Its suffix is `shipper`. */
data class ShipperCode(val value: String)

/**
 * A query over the events of every stream by a criteria object (`queryEvents(EventQuery)`): JasperFx.Events.ComplianceTests'
 * `Suites/EventQueryCompliance.cs` at JasperFx 3.35.0.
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

    // ---- tags ----

    private fun appendTagged(data: Any, vararg tags: Any) = openSession().use { appendTaggedEvent(it, UUID.randomUUID(), data, *tags) }

    private fun byTag(vararg tags: Any): EventTagQuery = EventTagQuery().also { query -> tags.forEach { query.or(it) } }

    @Test
    fun filters_by_tag_conditions() {
        val matching = ManifestId(UUID.randomUUID())

        appendTagged(CargoLoaded("grain"), matching)
        appendTagged(CargoInspected("alice"), matching)
        appendTagged(CargoLoaded("coal"), ManifestId(UUID.randomUUID()))

        // And one event carrying no tag at all, so "returned everything" cannot pass.
        append(UUID.randomUUID(), CargoUnloaded("Lisbon"))

        val result = query(wide().tagConditions(byTag(matching)))

        assertEquals(2, result.totalCount())
        assertEquals(2, result.events().size)
        assertTrue(result.events().any { it.data() is CargoLoaded })
        assertTrue(result.events().any { it.data() is CargoInspected })
    }

    /** The tag conditions select events, and that selection is AND-combined with every other filter. */
    @Test
    fun tag_conditions_combine_with_the_other_filters_as_and() {
        val manifest = ManifestId(UUID.randomUUID())

        appendTagged(CargoLoaded("grain"), manifest)
        appendTagged(CargoInspected("alice"), manifest)

        // Same event type as the expected match, but untagged: caught if the type filter runs and the tag filter is
        // dropped.
        append(UUID.randomUUID(), CargoLoaded("coal"))

        val result = query(wide().tagConditions(byTag(manifest)).eventTypeName(eventTypeNameFor<CargoLoaded>()))

        assertEquals(1, result.totalCount())
        assertEquals("grain", (result.events().single().data() as CargoLoaded).cargo)
    }

    @Test
    fun filters_by_tags_and_sequence_window_together() {
        val manifest = ManifestId(UUID.randomUUID())

        appendTagged(CargoLoaded("tagged-early"), manifest)
        append(UUID.randomUUID(), CargoInspected("untagged"))
        appendTagged(CargoUnloaded("tagged-late"), manifest)
        append(UUID.randomUUID(), CargoLoaded("untagged-late"))

        val sequences = sequences(queryAll().events())

        // The window admits positions 1..3; the tag matches positions 0 and 2. Intersection: 2.
        val result = query(wide().tagConditions(byTag(manifest)).sequenceFloor(sequences[1]).sequenceCeiling(sequences[3]))

        assertEquals(1, result.totalCount())
        assertEquals(sequences[2], result.events().single().sequence())
        assertTrue(result.events().single().data() is CargoUnloaded)
    }

    private fun kitchenSink(tagFilter: (EventQuery.Builder, ManifestId, ShipperCode) -> EventQuery.Builder) {
        val manifest = ManifestId(UUID.randomUUID())
        val shipper = ShipperCode("acme")
        val streamId = UUID.randomUUID()
        val correlation = "sink-" + UUID.randomUUID()
        val causation = "cause-" + UUID.randomUUID()

        openSession().use { session ->
            session.correlationId = correlation
            session.causationId = causation
            session.lastModifiedBy = "sink-user"

            fun tagged(stream: UUID, data: Any, vararg tags: Any) =
                session.events.append(stream, session.events.buildEvent(data).withTags(tags.asList()))

            tagged(streamId, CargoLoaded("bullseye"), manifest, shipper)
            // Fails only the event type filter.
            tagged(streamId, CargoInspected("decoy"), manifest, shipper)
            // Fails only the tag filter: the trap for a store that stops at the first of two entries.
            tagged(streamId, CargoLoaded("one-tag"), shipper)
            // Fails only the stream filter.
            tagged(UUID.randomUUID(), CargoLoaded("wrong-stream"), manifest, shipper)
            session.saveChanges()
        }

        // Fails the tag, correlation, causation and user filters at once.
        append(streamId, CargoLoaded("untagged"))

        val all = queryAll().events()
        assertEquals(5, all.size)

        // The windows span everything seeded: present, honored, and deliberately not the thing that decides.
        val query = wide().streamId(streamId.toString()).eventTypeName(eventTypeNameFor<CargoLoaded>())
            .eventTypeNames(eventTypeNameFor<CargoUnloaded>()).correlationId(correlation).causationId(causation).userName("sink-user")
            .timestampFrom(all.minOf { it.timestamp()!! }).timestampTo(all.maxOf { it.timestamp()!! })
            .sequenceFloor(all.first().sequence()).sequenceCeiling(all.last().sequence())
        val result = query(tagFilter(query, manifest, shipper))

        assertEquals(1, result.totalCount())
        assertEquals("bullseye", (result.events().single().data() as CargoLoaded).cargo)
    }

    /**
     * Every filter at once, with a decoy for each. C# sets the causation id through an ambient `Activity`, which the
     * JVM has no twin of: the session is given one.
     */
    @Test
    fun a_kitchen_sink_query_isolates_exactly_one_event() {
        kitchenSink { query, manifest, _ -> query.tagConditions(byTag(manifest)) }
    }

    /**
     * [a_kitchen_sink_query_isolates_exactly_one_event]'s twin in the other tag spelling: every filter the suite's
     * configuration can express, at once, with each decoy failing a different single one.
     */
    @Test
    fun a_kitchen_sink_query_with_the_lossy_tag_filter_isolates_exactly_one_event() {
        // Both spellings of a name in one query, so neither is special-cased.
        kitchenSink { query, manifest, shipper -> query.tagValue("manifest", manifest.value.toString()).tagValue("ShipperCode", shipper.value) }
    }

    @Test
    fun overlapping_tag_conditions_do_not_duplicate_events() {
        val first = ManifestId(UUID.randomUUID())
        val second = ManifestId(UUID.randomUUID())

        // Carries BOTH tags, so both OR conditions match it.
        appendTagged(CargoLoaded("both"), first, second)
        appendTagged(CargoInspected("first-only"), first)
        append(UUID.randomUUID(), CargoLoaded("untagged"))

        val result = query(wide().tagConditions(byTag(first, second)))

        // The doubly-tagged event appears once. The total counts distinct events, not condition hits: a tag-table
        // join without a distinct reads three rows here.
        assertEquals(2, result.totalCount())
        assertEquals(2, sequences(result.events()).distinct().size)
        assertTrue(result.events().any { it.data() is CargoLoaded })
        assertTrue(result.events().any { it.data() is CargoInspected })
    }

    @Test
    fun a_tag_condition_scoped_to_an_event_type_narrows_the_unscoped_match() {
        val manifest = ManifestId(UUID.randomUUID())

        appendTagged(CargoLoaded("grain"), manifest)
        appendTagged(CargoInspected("alice"), manifest)

        assertEquals(2, query(wide().tagConditions(byTag(manifest))).totalCount())

        // The same tag value, but the condition itself carries the event type, which is not the query's own type
        // filter.
        val scoped = query(wide().tagConditions(EventTagQuery().or(CargoLoaded::class.java, manifest)))

        assertEquals(1, scoped.totalCount())
        assertTrue(scoped.events().single().data() is CargoLoaded)
    }

    @Test
    fun tagged_events_across_streams_return_in_global_sequence_order() {
        val manifest = ManifestId(UUID.randomUUID())

        appendTagged(CargoLoaded("first"), manifest)
        append(UUID.randomUUID(), CargoInspected("noise-1"))
        appendTagged(CargoInspected("second"), manifest)
        append(UUID.randomUUID(), CargoLoaded("noise-2"))
        appendTagged(CargoUnloaded("third"), manifest)

        val all = sequences(queryAll().events())
        val result = query(wide().tagConditions(byTag(manifest)))

        // Three streams, so a per-stream or per-tag-table ordering shows here where the single-stream tests cannot
        // see it.
        assertEquals(3, result.totalCount())
        assertEquals(listOf(all[0], all[2], all[4]), sequences(result.events()))
    }

    // ---- the lossy name/value tag filter (jasperfx#801) ----
    //
    // It differs from the tag conditions in two ways this section pins down: entries are AND'd rather than OR'd, and
    // names and values are matched as text.

    /**
     * Two tagged events and two decoys: one carrying the same tag type at a different value, one carrying no tag at
     * all. Both decoys survive a store that drops the filter.
     */
    private fun seedTaggedManifests(): ManifestId {
        val matching = ManifestId(UUID.randomUUID())

        appendTagged(CargoLoaded("grain"), matching)
        appendTagged(CargoInspected("alice"), matching)
        appendTagged(CargoLoaded("coal"), ManifestId(UUID.randomUUID()))
        append(UUID.randomUUID(), CargoUnloaded("Lisbon"))

        return matching
    }

    @Test
    fun filters_by_a_tag_name_and_value() {
        val matching = seedTaggedManifests()

        val result = query(wide().tagValue("manifest", matching.value.toString()))

        assertEquals(2, result.totalCount())
        assertEquals(2, result.events().size)
        assertTrue(result.events().any { it.data() is CargoLoaded })
        assertTrue(result.events().any { it.data() is CargoInspected })
    }

    /**
     * Either spelling of the name is the same registered tag type: the class's simple name or the table suffix, which
     * this suite registers as different strings.
     */
    @Test
    fun a_tag_name_is_either_the_table_suffix_or_the_clr_type_name() {
        val matching = seedTaggedManifests()

        val bySuffix = query(wide().tagValue("manifest", matching.value.toString()))
        val byTypeName = query(wide().tagValue("ManifestId", matching.value.toString()))

        assertEquals(2, bySuffix.totalCount())
        assertEquals(2, byTypeName.totalCount())
        assertEquals(sequences(bySuffix.events()), sequences(byTypeName.events()))
    }

    @Test
    fun tag_name_matching_is_case_insensitive() {
        val matching = seedTaggedManifests()

        for (name in listOf("MANIFEST", "Manifest", "manifestid", "MANIFESTID")) {
            val result = query(wide().tagValue(name, matching.value.toString()))
            assertEquals(2, result.totalCount(), "the tag name spelling '$name' should have resolved")
        }
    }

    /** The value is matched against the text of the stored tag value, whatever the case of either. */
    @Test
    fun a_tag_value_matches_regardless_of_its_casing() {
        val matching = seedTaggedManifests()

        val lower = query(wide().tagValue("manifest", matching.value.toString().lowercase()))
        val upper = query(wide().tagValue("manifest", matching.value.toString().uppercase()))

        assertEquals(2, lower.totalCount())
        assertEquals(2, upper.totalCount())
        assertEquals(sequences(lower.events()), sequences(upper.events()))
    }

    /** Entries are AND'd, the opposite of the tag conditions. */
    @Test
    fun multiple_tag_entries_are_combined_with_and() {
        val manifest = ManifestId(UUID.randomUUID())
        val shipper = ShipperCode("acme")

        appendTagged(CargoLoaded("both"), manifest, shipper)
        appendTagged(CargoInspected("manifest-only"), manifest)
        appendTagged(CargoUnloaded("shipper-only"), shipper)

        val result = query(wide().tagValues(mapOf("manifest" to manifest.value.toString(), "shipper" to shipper.value)))

        // Exactly the event carrying both, once.
        assertEquals(1, result.totalCount())
        assertEquals("both", (result.events().single().data() as CargoLoaded).cargo)
    }

    @Test
    fun tag_values_combine_with_the_other_filters_as_and() {
        val manifest = ManifestId(UUID.randomUUID())

        appendTagged(CargoLoaded("tagged-early"), manifest)
        append(UUID.randomUUID(), CargoLoaded("untagged"))
        appendTagged(CargoLoaded("tagged-late"), manifest)
        appendTagged(CargoInspected("wrong-type"), manifest)

        val sequences = sequences(queryAll().events())

        // The window admits positions 1..3, the type filter keeps the two Loaded events of that span, and the tag
        // filter drops the untagged one. Each decoy fails exactly one filter.
        val result = query(
            wide().tagValue("manifest", manifest.value.toString()).eventTypeName(eventTypeNameFor<CargoLoaded>())
                .sequenceFloor(sequences[1]).sequenceCeiling(sequences[3]),
        )

        assertEquals(1, result.totalCount())
        assertEquals(sequences[2], result.events().single().sequence())
        assertEquals("tagged-late", (result.events().single().data() as CargoLoaded).cargo)
    }

    /** What jasperfx#801 keeps: a tag query has pages and a truthful total. */
    @Test
    fun the_lossy_tag_filter_keeps_paging_and_the_total_count() {
        val manifest = ManifestId(UUID.randomUUID())

        for (i in 0 until 5) {
            appendTagged(CargoLoaded("match-$i"), manifest)

            // Interleaved untagged noise, so the matching sequences are non-contiguous and a store paging BEFORE
            // filtering produces short or bleeding pages.
            append(UUID.randomUUID(), CargoInspected("noise-$i"))
        }

        val unpaged = query(wide().tagValue("manifest", manifest.value.toString()))
        assertEquals(5, unpaged.totalCount())

        val pages = (1..3).map { query(EventQuery.builder().tagValue("manifest", manifest.value.toString()).pageNumber(it).pageSize(2)) }

        for (page in pages) {
            // The filtered total, identical on every page: not the page size and not the store size.
            assertEquals(5, page.totalCount())
            assertTrue(page.events().all { it.data() is CargoLoaded })
        }

        assertEquals(listOf(2, 2, 1), pages.map { it.events().size })
        assertEquals(sequences(unpaged.events()), pages.flatMap { sequences(it.events()) })
    }

    @Test
    fun a_tag_value_matching_nothing_is_an_empty_answer_not_an_error() {
        seedTaggedManifests()

        // A registered tag name at a value nothing carries: a truthful zero, never a throw.
        val result = query(wide().tagValue("manifest", UUID.randomUUID().toString()))

        assertEquals(0, result.totalCount())
        assertTrue(result.events().isEmpty())
    }

    /** An unregistered tag name is refused rather than answered empty, and the message names what is registered. */
    @Test
    fun an_unregistered_tag_name_is_refused() {
        seedInterleaved()

        val ex = assertThrows<IllegalArgumentException> { query(wide().tagValue("no_such_tag", "whatever")) }

        assertTrue(ex.message!!.contains("no_such_tag"), ex.message)
        assertTrue(ex.message!!.contains("ManifestId"), ex.message)
    }

    /** The two tag spellings are alternatives, not a combination, and supplying both is refused. */
    @Test
    fun supplying_both_tag_spellings_is_refused() {
        val manifest = ManifestId(UUID.randomUUID())
        appendTagged(CargoLoaded("grain"), manifest)

        assertThrows<IllegalArgumentException> { query(wide().tagConditions(byTag(manifest)).tagValue("manifest", manifest.value.toString())) }
    }

    // ---- filters against data that contains none of it ----

    /** Every filter, one at a time, against seeded data that matches none of it: a truthful zero each time, never a throw. */
    @Test
    fun every_filter_alone_returns_an_empty_answer_when_nothing_matches() {
        seedInterleaved()

        val nonMatching = listOf(
            wide().eventTypeName("no_such_event_type"),
            wide().eventTypeNames("no_such_event_type", "nor_this_one"),
            wide().streamId(UUID.randomUUID().toString()),
            wide().correlationId("corr-" + UUID.randomUUID()),
            wide().causationId("cause-" + UUID.randomUUID()),
            wide().userName("user-" + UUID.randomUUID()),
            wide().tagConditions(byTag(ManifestId(UUID.randomUUID()))),
            wide().tagValue("manifest", UUID.randomUUID().toString()),
        )

        for (query in nonMatching) {
            val result = query(query)

            assertEquals(0, result.totalCount(), "the ${query.build().specifiedFilters()} filter should have matched nothing")
            assertTrue(result.events().isEmpty())
        }
    }
}
