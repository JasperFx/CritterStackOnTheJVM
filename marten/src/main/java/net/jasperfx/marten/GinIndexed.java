package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * This document type's table has a GIN index on the whole document, with {@code jsonb_path_ops}: Marten's
 * {@code [GinIndexed]}. The same as {@code ginIndexJsonData()} on the mapping.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface GinIndexed {
}
