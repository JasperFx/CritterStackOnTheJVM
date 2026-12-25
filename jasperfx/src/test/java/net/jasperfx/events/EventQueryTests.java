package net.jasperfx.events;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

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
 * <p>Not ported: the facts on the two tag spellings (they join with the tags), and the two JSON round trips,
 * since {@code jasperfx} has no serializer of its own.
 */
class EventQueryTests {
    private static final Set<EventQueryFilter> NONE = Set.of();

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
    }

    /** C#'s {@code a_fully_loaded_query_specifies_all_but_one_tag_spelling}, with no tag spelling to leave out. */
    @Test
    void a_fully_loaded_query_specifies_all() {
        EventQuery loaded = EventQuery.builder()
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
            .sequenceCeiling(100L)
            .build();

        assertEquals(EventQueryFilter.all(), loaded.specifiedFilters());

        // A fully implemented store declares all and takes it.
        assertDoesNotThrow(() -> loaded.assertFiltersAreSupported(EventQueryFilter.all()));
    }

    @Test
    void baseline_is_exactly_the_pre_737_surface() {
        assertEquals(
            EnumSet.of(EventQueryFilter.EVENT_TYPE_NAME, EventQueryFilter.STREAM_ID, EventQueryFilter.CORRELATION_ID,
                EventQueryFilter.CAUSATION_ID, EventQueryFilter.USER_NAME, EventQueryFilter.TENANT_ID),
            EventQueryFilter.baseline());

        assertEquals(EnumSet.of(EventQueryFilter.TIMESTAMP_FROM, EventQueryFilter.TIMESTAMP_TO), EventQueryFilter.timestampWindow());
        assertEquals(EnumSet.of(EventQueryFilter.SEQUENCE_FLOOR, EventQueryFilter.SEQUENCE_CEILING), EventQueryFilter.sequenceWindow());
        assertEquals(EnumSet.allOf(EventQueryFilter.class), EventQueryFilter.all());
    }

    @Test
    void passes_when_every_supplied_filter_is_declared() {
        EventQuery query = EventQuery.builder().eventTypeName("a").streamId("s").build();

        assertDoesNotThrow(() -> query.assertFiltersAreSupported(EventQueryFilter.baseline()));
    }

    @Test
    void throws_not_supported_naming_exactly_the_unsupported_fields() {
        EventQuery query = EventQuery.builder().streamId("s").timestampFrom(Instant.now()).sequenceCeiling(9L).build();

        // A store still on the pre-737 surface: the stream is fine, the two windows are not.
        UnsupportedOperationException ex = assertThrows(UnsupportedOperationException.class,
            () -> query.assertFiltersAreSupported(EventQueryFilter.baseline()));

        assertTrue(ex.getMessage().contains("EventQuery.timestampFrom"), ex.getMessage());
        assertTrue(ex.getMessage().contains("EventQuery.sequenceCeiling"), ex.getMessage());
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
        EventQuery first = EventQuery.builder().streamId("s").eventTypeNames("a").sequenceFloor(3L).pageSize(10).build();
        EventQuery second = first.toBuilder().eventTypeNames("b", "c").pageNumber(2).build();

        assertEquals(List.of("a"), first.eventTypeNames());
        assertEquals(1, first.pageNumber());
        assertEquals(List.of("b", "c"), second.eventTypeNames());
        assertEquals("s", second.streamId());
        assertEquals(3L, second.sequenceFloor());
        assertEquals(10, second.pageSize());
        assertEquals(2, second.pageNumber());
        assertThrows(UnsupportedOperationException.class, () -> first.eventTypeNames().add("x"));
        assertThrows(UnsupportedOperationException.class, () -> first.specifiedFilters().add(EventQueryFilter.TENANT_ID));
    }
}
