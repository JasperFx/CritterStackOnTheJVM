package net.jasperfx.events;

import net.jasperfx.events.tags.EventTagQuery;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JasperFx's {@code EventTests/EventQueryTests.cs} (jasperfx#737): the criteria object of a query over events and
 * its guard rail, {@code assertFiltersAreSupported}, which keeps a store from silently ignoring a filter it has not
 * implemented. The behavioral half (does it actually filter) is the shared compliance suite,
 * {@code EventQueryCompliance}.
 *
 * <p>Not ported: the two JSON round trips, since {@code jasperfx} has no serializer of its own.
 */
class EventQueryTests {
    private static final Set<EventQueryFilter> NONE = Set.of();

    private record QueryManifest(String value) {}

    private static EventTagQuery byManifest() { return EventTagQuery.forTag(new QueryManifest("m-1")); }

    private static Set<EventQueryFilter> allBut(EventQueryFilter filter) {
        Set<EventQueryFilter> filters = EnumSet.copyOf(EventQueryFilter.all());
        filters.remove(filter);
        return filters;
    }

    @Test
    void specified_filters_is_none_on_an_empty_query() {
        assertEquals(NONE, EventQuery.all().specifiedFilters());
        assertEquals(NONE, EventQuery.builder().build().specifiedFilters());
    }

    @Test
    void paging_is_not_a_filter() {
        EventQuery query = EventQuery.builder().pageNumber(7).pageSize(3).build();

        assertEquals(NONE, query.specifiedFilters());

        // And therefore never trips the guard rail, even against a store declaring nothing.
        assertDoesNotThrow(() -> query.assertFiltersAreSupported(NONE));
    }

    @Test
    void specified_filters_reflects_each_supplied_field() {
        assertEquals(Set.of(EventQueryFilter.EVENT_TYPE_NAME), EventQuery.builder().eventTypeName("a").build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.EVENT_TYPE_NAMES), EventQuery.builder().eventTypeNames("a", "b").build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.STREAM_ID), EventQuery.builder().streamId("s").build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.CORRELATION_ID), EventQuery.builder().correlationId("c").build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.CAUSATION_ID), EventQuery.builder().causationId("c").build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.USER_NAME), EventQuery.builder().userName("u").build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.TENANT_ID), EventQuery.builder().tenantId("t").build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.TIMESTAMP_FROM), EventQuery.builder().timestampFrom(Instant.now()).build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.TIMESTAMP_TO), EventQuery.builder().timestampTo(Instant.now()).build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.SEQUENCE_FLOOR), EventQuery.builder().sequenceFloor(1L).build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.SEQUENCE_CEILING), EventQuery.builder().sequenceCeiling(100L).build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.TAG_CONDITIONS), EventQuery.builder().tagConditions(byManifest()).build().specifiedFilters());
        assertEquals(Set.of(EventQueryFilter.TAG_VALUES), EventQuery.builder().tagValue("manifest", "m-1").build().specifiedFilters());
    }

    /** Every filter at once, in each of its two tag spellings: the two are exclusive, so no query specifies them all. */
    @Test
    void a_fully_loaded_query_specifies_all_but_one_tag_spelling() {
        Supplier<EventQuery.Builder> loaded = () -> EventQuery.builder()
            .eventTypeName("a")
            .eventTypeNames("b")
            .streamId("s")
            .correlationId("corr")
            .causationId("cause")
            .userName("u")
            .tenantId("t")
            .timestampFrom(Instant.now().minusSeconds(86_400))
            .timestampTo(Instant.now())
            .sequenceFloor(1L)
            .sequenceCeiling(100L);

        EventQuery rich = loaded.get().tagConditions(byManifest()).build();
        assertEquals(allBut(EventQueryFilter.TAG_VALUES), rich.specifiedFilters());

        EventQuery lossy = loaded.get().tagValue("manifest", "m-1").build();
        assertEquals(allBut(EventQueryFilter.TAG_CONDITIONS), lossy.specifiedFilters());

        // A fully implemented store declares all and takes either.
        assertDoesNotThrow(() -> rich.assertFiltersAreSupported(EventQueryFilter.all()));
        assertDoesNotThrow(() -> lossy.assertFiltersAreSupported(EventQueryFilter.all()));
    }

    /** C#'s {@code an_empty_tag_values_dictionary_is_no_filter}. */
    @Test
    void an_empty_tag_values_dictionary_is_no_filter() {
        assertEquals(NONE, EventQuery.builder().tagValues(Map.of()).build().specifiedFilters());
    }

    @Test
    void the_two_tag_spellings_cannot_be_combined() {
        EventQuery query = EventQuery.builder().tagConditions(byManifest()).tagValue("manifest", "m-1").build();

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, query::assertIsWellFormed);
        assertTrue(ex.getMessage().contains("EventQuery.tagConditions"), ex.getMessage());
        assertTrue(ex.getMessage().contains("EventQuery.tagValues"), ex.getMessage());

        // The guard rail every store calls refuses it too, ahead of what the store supports.
        assertThrows(IllegalArgumentException.class, () -> query.assertFiltersAreSupported(EventQueryFilter.all()));
        assertThrows(IllegalArgumentException.class, () -> query.assertFiltersAreSupported(EventQueryFilter.baseline()));
    }

    @Test
    void either_tag_spelling_alone_is_well_formed() {
        assertDoesNotThrow(EventQuery.builder().tagConditions(byManifest()).build()::assertIsWellFormed);
        assertDoesNotThrow(EventQuery.builder().tagValue("manifest", "m-1").build()::assertIsWellFormed);
        assertDoesNotThrow(EventQuery.all()::assertIsWellFormed);
    }

    @Test
    void a_store_without_the_lossy_tag_form_refuses_it_by_name() {
        EventQuery query = EventQuery.builder().streamId("s").tagValue("manifest", "m-1").build();

        UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
            () -> query.assertFiltersAreSupported(allBut(EventQueryFilter.TAG_VALUES)));

        assertTrue(ex.getMessage().contains("EventQuery.tagValues"), ex.getMessage());
        assertFalse(ex.getMessage().contains("EventQuery.streamId"), ex.getMessage());
    }

    @Test
    void baseline_is_exactly_the_pre_737_surface() {
        assertEquals(
            EnumSet.of(EventQueryFilter.EVENT_TYPE_NAME, EventQueryFilter.STREAM_ID, EventQueryFilter.CORRELATION_ID,
                EventQueryFilter.CAUSATION_ID, EventQueryFilter.USER_NAME, EventQueryFilter.TENANT_ID),
            EventQueryFilter.baseline());

        assertEquals(EnumSet.of(EventQueryFilter.TIMESTAMP_FROM, EventQueryFilter.TIMESTAMP_TO), EventQueryFilter.timestampWindow());
        assertEquals(EnumSet.of(EventQueryFilter.SEQUENCE_FLOOR, EventQueryFilter.SEQUENCE_CEILING), EventQueryFilter.sequenceWindow());
        assertEquals(EnumSet.of(EventQueryFilter.TAG_CONDITIONS, EventQueryFilter.TAG_VALUES), EventQueryFilter.tags());
        assertEquals(EnumSet.allOf(EventQueryFilter.class), EventQueryFilter.all());
    }

    @Test
    void passes_when_every_supplied_filter_is_declared() {
        EventQuery query = EventQuery.builder().eventTypeName("a").streamId("s").build();

        assertDoesNotThrow(() -> query.assertFiltersAreSupported(EventQueryFilter.baseline()));
    }

    @Test
    void throws_not_supported_naming_exactly_the_unsupported_fields() {
        EventQuery query = EventQuery.builder().streamId("s").timestampFrom(Instant.now()).sequenceCeiling(9L).tagConditions(byManifest()).build();

        // A store still on the pre-737 surface: the stream is fine, the two windows and the tags are not.
        UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
            () -> query.assertFiltersAreSupported(EventQueryFilter.baseline()));

        assertTrue(ex.getMessage().contains("EventQuery.timestampFrom"), ex.getMessage());
        assertTrue(ex.getMessage().contains("EventQuery.sequenceCeiling"), ex.getMessage());
        assertTrue(ex.getMessage().contains("EventQuery.tagConditions"), ex.getMessage());
        assertFalse(ex.getMessage().contains("EventQuery.streamId"), ex.getMessage());
    }

    @Test
    void an_empty_event_type_names_list_is_no_filter() {
        // The default list must not read as a supplied filter, or every caller would trip the guard rail of a
        // store that has not implemented the list.
        assertEquals(NONE, EventQuery.builder().eventTypeNames(List.of()).build().specifiedFilters());
        assertTrue(EventQuery.all().combinedEventTypeNames().isEmpty());
    }

    @Test
    void combined_event_type_names_folds_the_single_name_into_the_list() {
        assertEquals(List.of("a"), EventQuery.builder().eventTypeName("a").build().combinedEventTypeNames());
        assertEquals(List.of("b", "c"), EventQuery.builder().eventTypeNames("b", "c").build().combinedEventTypeNames());

        // Both supplied: the union, single name first, so one code path serves both spellings.
        assertEquals(List.of("a", "b", "c"), EventQuery.builder().eventTypeName("a").eventTypeNames("b", "c").build().combinedEventTypeNames());
    }

    @Test
    void combined_event_type_names_is_distinct() {
        assertEquals(List.of("a", "b"), EventQuery.builder().eventTypeName("a").eventTypeNames("a", "b", "b").build().combinedEventTypeNames());
    }

    // ---- the JVM's own: the builder ----

    @Test
    void the_defaults_are_jasperfxs() {
        EventQuery query = EventQuery.all();

        assertEquals(1, query.pageNumber());
        assertEquals(50, query.pageSize());
        assertTrue(query.eventTypeNames().isEmpty());
    }

    @Test
    void a_query_is_immutable_and_its_builder_copies_it() {
        EventQuery first = EventQuery.builder().streamId("s").eventTypeNames("a").sequenceFloor(3L).pageSize(10).tagValue("manifest", "m-1")
            .includeTags(true).build();
        EventQuery second = first.toBuilder().eventTypeNames("b", "c").pageNumber(2).build();

        assertEquals(List.of("a"), first.eventTypeNames());
        assertEquals(1, first.pageNumber());
        assertEquals(List.of("b", "c"), second.eventTypeNames());
        assertEquals("s", second.streamId());
        assertEquals(3L, second.sequenceFloor());
        assertEquals(10, second.pageSize());
        assertEquals(2, second.pageNumber());
        assertEquals(Map.of("manifest", "m-1"), second.tagValues());
        assertTrue(second.includeTags());
        assertThrows(UnsupportedOperationException.class, () -> first.tagValues().put("x", "y"));
        assertThrows(UnsupportedOperationException.class, () -> first.eventTypeNames().add("x"));
        assertThrows(UnsupportedOperationException.class, () -> first.specifiedFilters().add(EventQueryFilter.TENANT_ID));
    }
}
