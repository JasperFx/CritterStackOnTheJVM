package net.jasperfx.events.tags;

import static net.jasperfx.events.tags.TagTestTypes.CourseId;
import static net.jasperfx.events.tags.TagTestTypes.StudentId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.BEvent;
import net.jasperfx.events.CEvent;
import net.jasperfx.events.DEvent;
import org.junit.jupiter.api.Test;

/** JasperFx's {@code EventTests/Tags/EventTagQueryTests.cs}. */
class EventTagQueryTests {
    private final StudentId student = new StudentId("student-1");
    private final CourseId course = new CourseId("course-1");

    private static EventTagQueryCondition condition(Class<?> eventType, Object tag) {
        return new EventTagQueryCondition(eventType, tag.getClass(), tag);
    }

    @Test
    void empty_query_has_no_conditions() { assertTrue(new EventTagQuery().conditions().isEmpty()); }

    @Test
    void or_with_event_type_and_tag() {
        assertEquals(List.of(condition(AEvent.class, student)), new EventTagQuery().or(AEvent.class, student).conditions());
    }

    @Test
    void or_with_tag_only() {
        assertEquals(List.of(condition(null, student)), new EventTagQuery().or(student).conditions());
    }

    @Test
    void multiple_or_conditions() {
        assertEquals(List.of(condition(AEvent.class, student), condition(BEvent.class, course)),
            new EventTagQuery().or(AEvent.class, student).or(BEvent.class, course).conditions());
    }

    @Test
    void tag_types_returns_distinct_types() {
        assertEquals(List.of(StudentId.class, CourseId.class),
            new EventTagQuery().or(AEvent.class, student).or(BEvent.class, new StudentId("student-2")).or(CEvent.class, course).tagTypes());
    }

    @Test
    void fluent_api_returns_same_instance() {
        var query = new EventTagQuery();
        assertSame(query, query.or(AEvent.class, student));
    }

    @Test
    void for_static_factory_creates_query_with_tag_context() {
        assertEquals(List.of(condition(AEvent.class, student)), EventTagQuery.forTag(student).andEventsOfType(AEvent.class).conditions());
    }

    @Test
    void for_alone_selects_every_event_with_the_tag() {
        assertEquals(List.of(condition(null, student)), EventTagQuery.forTag(student).conditions());
    }

    @Test
    void for_then_or_selects_events_with_either_tag() {
        assertEquals(List.of(condition(null, student), condition(null, course)), EventTagQuery.forTag(student).or(course).conditions());
    }

    @Test
    void for_with_multiple_event_types() {
        assertEquals(List.of(condition(AEvent.class, course), condition(BEvent.class, course), condition(CEvent.class, course)),
            EventTagQuery.forTag(course).andEventsOfType(AEvent.class, BEvent.class, CEvent.class).conditions());
    }

    @Test
    void shorthand_produces_same_result_as_verbose() {
        var verbose = new EventTagQuery().or(AEvent.class, course).or(BEvent.class, course).or(CEvent.class, student);
        var shorthand = EventTagQuery.forTag(course).andEventsOfType(AEvent.class, BEvent.class).or(student).andEventsOfType(CEvent.class);
        assertEquals(verbose.conditions(), shorthand.conditions());
    }

    @Test
    void and_events_of_type_with_four_types() {
        assertEquals(List.of(AEvent.class, BEvent.class, CEvent.class, DEvent.class),
            EventTagQuery.forTag(course).andEventsOfType(AEvent.class, BEvent.class, CEvent.class, DEvent.class)
                .conditions().stream().map(EventTagQueryCondition::eventType).toList());
    }

    @Test
    void and_events_of_type_throws_without_tag_context() {
        assertThrows(IllegalStateException.class, () -> new EventTagQuery().andEventsOfType(AEvent.class));
    }

    /** The JVM's own: with no event type the condition would vanish, and a class or a list is no tag. */
    @Test
    void what_is_no_tag_or_no_type_is_refused() {
        assertThrows(IllegalArgumentException.class, () -> EventTagQuery.forTag(student).andEventsOfType());
        assertThrows(IllegalArgumentException.class, () -> new EventTagQuery().or(AEvent.class));
        assertThrows(IllegalArgumentException.class, () -> EventTagQuery.forTag(List.of(student)));
    }

    @Test
    void a_copy_changes_apart_from_the_original() {
        var query = EventTagQuery.forTag(student);
        var copy = query.copy();
        query.or(course);
        assertEquals(1, copy.conditions().size());
    }
}
