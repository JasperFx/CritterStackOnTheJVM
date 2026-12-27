package net.jasperfx.events.tags;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.jasperfx.ConcurrencyException;
import net.jasperfx.events.DcbConcurrencyException;
import net.jasperfx.events.EventTag;
import org.junit.jupiter.api.Test;

/** JasperFx's {@code EventTests/Tags/DcbConflictDetailsTests.cs}. .NET adds a link to its documentation to each message. */
class DcbConflictDetailsTests {
    record CourseId(UUID value) {}
    record StudentId(UUID value) {}
    record OpeningDay(LocalDate value) {}

    private static final EventTagQuery QUERY = new EventTagQuery().or(new CourseId(UUID.randomUUID()));

    private static DcbConcurrencyException violation(long lastSeen, Long sequence, List<EventTag> tags, String eventType) {
        return new DcbConcurrencyException(QUERY, lastSeen, sequence, tags, eventType);
    }

    @Test
    void the_original_constructor_keeps_its_message_and_says_nothing_more() {
        var ex = new DcbConcurrencyException(QUERY, 48190);

        assertEquals("DCB consistency violation: new events matching the tag query were appended after sequence 48190", ex.getMessage());
        assertNull(ex.getConflictingSequence());
        assertEquals(List.of(), ex.getConflictingTags());
        assertNull(ex.getConflictingEventType());
        assertInstanceOf(ConcurrencyException.class, ex);
    }

    @Test
    void no_details_at_all_is_the_original_message() {
        assertEquals("DCB consistency violation: new events matching the tag query were appended after sequence 7",
            violation(7, null, List.of(), null).getMessage());
    }

    @Test
    void every_detail_is_carried_and_written_into_the_message() {
        var course = new CourseId(UUID.randomUUID());

        var ex = violation(48190, 48211L, List.of(new EventTag(CourseId.class, course)), "course_capacity_changed");

        assertSame(QUERY, ex.getQuery());
        assertEquals(48190, ex.getLastSeenSequence());
        assertEquals(48211L, ex.getConflictingSequence());
        assertEquals(List.of(new EventTag(CourseId.class, course)), ex.getConflictingTags());
        assertEquals("course_capacity_changed", ex.getConflictingEventType());
        assertEquals("DCB consistency violation: an event matching " + course
            + " (course_capacity_changed, sequence 48211) was appended after sequence 48190", ex.getMessage());
    }

    @Test
    void a_strong_typed_tag_renders_with_its_type_and_value() {
        var course = new CourseId(UUID.randomUUID());

        var message = violation(1, 2L, List.of(new EventTag(CourseId.class, course)), null).getMessage();
        assertTrue(message.contains("CourseId"), message);
        assertTrue(message.contains(course.value().toString()), message);
    }

    @Test
    void a_primitive_tag_value_renders_as_name_equals_value() {
        assertEquals("DCB consistency violation: an event matching String=C-12 (sequence 2) was appended after sequence 1",
            violation(1, 2L, List.of(new EventTag(String.class, "C-12")), null).getMessage());
    }

    @Test
    void several_tags_are_all_named() {
        var course = new CourseId(UUID.randomUUID());
        var student = new StudentId(UUID.randomUUID());

        var message = violation(1, 2L, List.of(new EventTag(CourseId.class, course), new EventTag(StudentId.class, student)), null).getMessage();
        assertTrue(message.contains("matching " + course + ", " + student + " (sequence 2)"), message);
    }

    @Test
    void a_sequence_without_tags_names_the_tag_query() {
        assertEquals("DCB consistency violation: an event matching the tag query (sequence 12) was appended after sequence 10",
            violation(10, 12L, null, null).getMessage());
    }

    @Test
    void an_event_type_without_a_sequence_is_still_named() {
        assertEquals("DCB consistency violation: an event matching the tag query (enrolled) was appended after sequence 10",
            violation(10, null, null, "enrolled").getMessage());
    }

    @Test
    void sequences_are_written_without_grouping_in_any_culture() {
        var locale = Locale.getDefault();
        try {
            Locale.setDefault(Locale.GERMANY);
            var message = violation(1234567, 1234568L, null, null).getMessage();
            assertTrue(message.contains("(sequence 1234568) was appended after sequence 1234567"), message);
        } finally {
            Locale.setDefault(locale);
        }
    }

    /** Describing the conflict must never hide it. No fact of JasperFx's holds it. */
    @Test
    void a_tag_that_cannot_be_printed_is_named_by_its_type() {
        class Unprintable {
            @Override public String toString() { throw new IllegalStateException("no text"); }
        }
        var message = violation(1, 2L, List.of(new EventTag(Unprintable.class, new Unprintable()),
            new EventTag(OpeningDay.class, new OpeningDay(LocalDate.of(2026, 3, 1)))), null).getMessage();
        assertTrue(message.contains("matching Unprintable, OpeningDay[value=2026-03-01] (sequence 2)"), message);
    }
}
