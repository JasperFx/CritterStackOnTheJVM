package net.jasperfx.events.tags;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.UUID;
import net.jasperfx.events.EventTag;
import org.junit.jupiter.api.Test;

/** The rules of JasperFx's {@code EventTagInference}, which has no tests of its own; and what a public member is on the JVM. */
class EventTagInferenceTests {
    public record StudentId(UUID value) {}
    public record CourseId(UUID value) {}
    public record Other(UUID value) {}

    record Graded(StudentId student, CourseId course, int grade) {}
    record Moved(CourseId from, CourseId to, StudentId student) {}
    record Raw(UUID student) {}

    static class Base {
        private final StudentId student;
        Base(StudentId student) { this.student = student; }
        public StudentId getStudent() { return student; }
    }

    static class Derived extends Base {
        private final CourseId course;
        public final Other other;
        private final CourseId hidden;
        Derived(StudentId student, CourseId course, Other other) {
            super(student);
            this.course = course;
            this.other = other;
            this.hidden = course;
        }
        public CourseId course() { return course; }
        public Other computeOther() { return other; }
        private CourseId getHidden() { return hidden; }
        public static StudentId getDefaultStudent() { return new StudentId(UUID.randomUUID()); }
    }

    private static final List<TagTypeRegistration> REGISTERED =
        List.of(TagTypeRegistration.create(CourseId.class), TagTypeRegistration.create(StudentId.class), TagTypeRegistration.create(Other.class));

    private final StudentId student = new StudentId(UUID.randomUUID());
    private final CourseId course = new CourseId(UUID.randomUUID());

    @Test
    void one_tag_for_each_registered_type_in_the_order_they_are_registered() {
        assertEquals(List.of(new EventTag(CourseId.class, course), new EventTag(StudentId.class, student)),
            EventTagInference.inferTags(new Graded(student, course, 90), REGISTERED));
    }

    @Test
    void two_members_of_one_type_infer_nothing_for_it() {
        assertEquals(List.of(new EventTag(StudentId.class, student)),
            EventTagInference.inferTags(new Moved(course, new CourseId(UUID.randomUUID()), student), REGISTERED));
    }

    @Test
    void a_member_that_is_null_infers_nothing() {
        assertEquals(List.of(new EventTag(CourseId.class, course)),
            EventTagInference.inferTags(new Graded(null, course, 90), REGISTERED));
    }

    @Test
    void the_value_a_tag_wraps_is_not_the_tag() {
        assertEquals(List.of(), EventTagInference.inferTags(new Raw(student.value()), REGISTERED));
    }

    @Test
    void a_type_that_is_not_registered_is_not_inferred() {
        assertEquals(List.of(new EventTag(StudentId.class, student)),
            EventTagInference.inferTags(new Graded(student, course, 90), List.of(REGISTERED.get(1))));
    }

    @Test
    void a_class_is_read_by_its_getters_its_accessors_and_its_public_fields_and_nothing_private_or_static() {
        var other = new Other(UUID.randomUUID());
        assertEquals(
            List.of(new EventTag(CourseId.class, course), new EventTag(StudentId.class, student), new EventTag(Other.class, other)),
            EventTagInference.inferTags(new Derived(student, course, other), REGISTERED));
    }
}
