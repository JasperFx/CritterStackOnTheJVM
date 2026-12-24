package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The member that holds the user name ({@code session.lastModifiedBy}) of the session that last wrote the document,
 * kept in the {@code last_modified_by} column. A {@code String}. As {@link CorrelationIdMetadata}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface LastModifiedByMetadata {
}
