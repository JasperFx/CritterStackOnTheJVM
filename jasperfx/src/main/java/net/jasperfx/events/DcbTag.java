package net.jasperfx.events;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a member of an event type as one of the event's Dynamic Consistency Boundary (DCB) tags: JasperFx's
 * {@code [DcbTag]}. When the event is built for appending, the member's value is added to it as a tag of the member's
 * declared type, exactly as if {@link Event#withTag(Object)} had been called.
 *
 * <pre>{@code
 * public record RosterUpdated(@DcbTag StudentId student, @DcbTag CourseId course, String note) {}
 * }</pre>
 *
 * <p>The member is a record component, a field or a method with no parameters, of the event's class or of a class it
 * extends. Its type has to be a registered tag type: a store whose tag types are discovered registers it when it is
 * built, if it knows the event type then; otherwise register it. An event with a member whose type is no registered
 * tag type is refused when it is built.
 *
 * <p>A tag type that is already on the event is left alone, and a member whose value is null adds no tag.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface DcbTag {
    /**
     * The tag type, when the member is not declared as it. A Kotlin {@code value class} member needs it, because
     * the JVM sees only what the class wraps: {@code @DcbTag(StudentId::class) val student: StudentId}. The value is
     * wrapped in the tag type. {@code void} means the member's declared type.
     */
    Class<?> value() default void.class;
}
