package net.jasperfx.events.tags;

import static net.jasperfx.events.tags.TagTestTypes.CourseId;
import static net.jasperfx.events.tags.TagTestTypes.InvoiceId;
import static net.jasperfx.events.tags.TagTestTypes.StudentId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventTag;
import org.junit.jupiter.api.Test;

/** JasperFx's {@code EventTests/Tags/EventTagTests.cs}, {@code WithTagsTests.cs} and {@code EventTagReadTests.cs}. */
class EventTagTests {
    private final StudentId student = new StudentId("student-1");
    private final CourseId course = new CourseId("course-1");

    private static EventTag tag(Object value) { return new EventTag(value.getClass(), value); }

    @Test
    void add_multiple_tags_of_different_types() {
        assertEquals(List.of(tag(student), tag(course)), Event.of(new AEvent()).withTag(student).withTag(course).tags());
    }

    @Test
    void add_multiple_tags_of_same_type() {
        var second = new StudentId("student-2");
        assertEquals(List.of(tag(student), tag(second)), Event.of(new AEvent()).withTag(student).withTag(second).tags());
    }

    @Test
    void tags_are_null_when_none_added() { assertNull(Event.of(new AEvent()).tags()); }

    @Test
    void with_tag_guid_based_id() {
        var invoice = new InvoiceId(UUID.randomUUID());
        assertEquals(List.of(tag(invoice)), Event.of(new AEvent()).withTag(invoice).tags());
    }

    @Test
    void add_raw_event_tag() {
        var raw = new EventTag(StudentId.class, "raw-value");
        assertEquals(List.of(raw), Event.of(new AEvent()).addTag(raw).tags());
    }

    @Test
    void with_tags_tags_every_element_with_the_element_type() {
        assertEquals(List.of(tag(student), tag(course)), Event.of(new AEvent()).withTags(List.of(student, course)).tags());
    }

    @Test
    void with_tags_of_an_empty_collection_adds_nothing() { assertNull(Event.of(new AEvent()).withTags(List.of()).tags()); }

    @Test
    void with_tags_refuses_a_null_collection() {
        assertThrows(NullPointerException.class, () -> Event.of(new AEvent()).withTags(null));
    }

    @Test
    void with_tag_refuses_a_collection_and_points_to_with_tags() {
        var e = Event.of(new AEvent());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> e.withTag(List.of(student))).getMessage().contains("withTags"));
        assertNull(e.tags());
    }

    @Test
    void with_tag_refuses_an_array() {
        assertThrows(IllegalArgumentException.class, () -> Event.of(new AEvent()).withTag(new StudentId[] {student}));
    }

    @Test
    void replacing_with_none_reads_as_read_and_empty() {
        assertEquals(List.of(), Event.of(new AEvent()).replaceTags(List.of()).tags());
    }

    @Test
    void replacing_sets_exactly_the_tags_given_once_each() {
        var e = Event.of(new AEvent()).withTag(new CourseId("another"));
        e.replaceTags(List.of(tag(course), tag(student), tag(course)));
        assertEquals(List.of(tag(course), tag(student)), e.tags());
    }

    @Test
    void a_tag_added_after_replacing_is_kept() {
        assertEquals(List.of(tag(course)), Event.of(new AEvent()).replaceTags(List.of()).withTag(course).tags());
    }
}
