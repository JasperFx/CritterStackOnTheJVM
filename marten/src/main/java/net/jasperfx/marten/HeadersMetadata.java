package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The member that holds the headers of the session that last wrote the document, kept in the {@code headers} column.
 * A {@code Map<String, Object>}. Marten has no attribute for it. The column is off by default in Marten 10, and this
 * annotation turns it on for the type.
 *
 * <p>A write puts the session's headers into the column and, before the document is serialized, onto a settable
 * member. A load does not read the column: the member has what the document's own JSON holds, as in Marten.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface HeadersMetadata {
}
