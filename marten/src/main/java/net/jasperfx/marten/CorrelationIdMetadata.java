package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The member that holds the correlation id of the session that last wrote the document, kept in the
 * {@code correlation_id} column. A {@code String}. Marten has no attribute for it: there the {@code ITracked}
 * interface maps the member, and the JVM has no marker interfaces. The column is off by default in Marten 10, and
 * this annotation turns it on for the type.
 *
 * <p>A write puts the session's value into the column and, before the document is serialized, onto a settable
 * member, so the session wins over what the document carried. A load reads the column into the member.
 *
 * A settable member (a Kotlin {@code var}, a Java setter, a public field) is set after the document is built; a read-only
 * one (a record component, a Kotlin {@code val}) is given the value through the constructor.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface CorrelationIdMetadata {
}
