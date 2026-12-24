package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The member a load reads {@code mt_last_modified} into, the server's time of the last write: Marten's
 * {@code [LastModifiedMetadata]}. An {@code Instant} or an {@code OffsetDateTime}.
 *
 * A settable member (a Kotlin {@code var}, a Java setter, a public field) is set after the document is built; a read-only
 * one (a record component, a Kotlin {@code val}) is given the value through the constructor.
 * A save does not change it: the time is the server's, and the next load has it.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface LastModifiedMetadata {
}
