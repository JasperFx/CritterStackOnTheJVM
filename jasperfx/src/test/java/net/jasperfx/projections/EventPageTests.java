package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import net.jasperfx.events.AEvent;
import net.jasperfx.events.Event;
import org.junit.jupiter.api.Test;

/** EventTests/Projections/EventPageTests.cs (JasperFx v3.38.1). */
class EventPageTests {
    private static Event<AEvent> eventAt(long sequence) {
        return Event.of(new AEvent()).sequence(sequence);
    }

    @Test
    void calculate_ceiling_when_page_is_full_uses_last_sequence() {
        var page = new EventPage(0);
        page.add(eventAt(4));
        page.add(eventAt(5));

        page.calculateCeiling(2, 1000);

        assertEquals(5, page.ceiling());
    }

    @Test
    void calculate_ceiling_when_page_is_not_full_uses_high_water_mark() {
        var page = new EventPage(0);
        page.add(eventAt(4));

        page.calculateCeiling(10, 1000);

        assertEquals(1000, page.ceiling());
    }

    @Test
    void calculate_ceiling_when_full_batch_was_entirely_skipped_does_not_throw() {
        var page = new EventPage(0);

        assertDoesNotThrow(() -> page.calculateCeiling(10, 1000, 10));

        assertEquals(1000, page.ceiling());
    }

    @Test
    void an_entirely_skipped_full_batch_claims_only_what_the_query_read() {
        var page = new EventPage(0).lastObservedSequence(10L);

        page.calculateCeiling(10, 1000, 10);

        assertEquals(10, page.ceiling());
    }

    @Test
    void an_entirely_skipped_full_batch_moves_past_the_poison_rows_without_passing_the_query() {
        var page = new EventPage(5).lastObservedSequence(15L);

        page.calculateCeiling(10, 1000, 10);

        assertEquals(15, page.ceiling());
        assertTrue(page.ceiling() > page.floor());
    }

    @Test
    void a_partly_skipped_full_batch_still_uses_its_last_surviving_event() {
        var page = new EventPage(0);
        page.add(eventAt(4));
        page.lastObservedSequence(9L);

        page.calculateCeiling(10, 1000, 9);

        assertEquals(4, page.ceiling());
    }

    @Test
    void an_unfilled_batch_ignores_the_last_observed_sequence() {
        var page = new EventPage(0).lastObservedSequence(7L);

        page.calculateCeiling(10, 1000, 2);

        assertEquals(1000, page.ceiling());
    }

    @Test
    void an_undetermined_sequence_sentinel_is_not_treated_as_an_observation() {
        var page = new EventPage(100).lastObservedSequence(-1L);

        page.calculateCeiling(10, 1000, 10);

        assertEquals(1000, page.ceiling());
    }

    @Test
    void an_observed_sequence_at_or_below_the_floor_is_not_trusted() {
        var page = new EventPage(100).lastObservedSequence(100L);

        page.calculateCeiling(10, 1000, 10);

        assertEquals(1000, page.ceiling());
    }

    @Test
    void an_observed_sequence_just_above_the_floor_is_trusted() {
        var page = new EventPage(100).lastObservedSequence(101L);

        page.calculateCeiling(10, 1000, 10);

        assertEquals(101, page.ceiling());
    }
}
