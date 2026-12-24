package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * This document type is stored with optimistic concurrency on its Guid version: Marten's
 * {@code [UseOptimisticConcurrency]}. A write goes through only while the stored version is still the one the
 * session loaded, or the one the document's {@link Version} member holds.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface UseOptimisticConcurrency {
}
