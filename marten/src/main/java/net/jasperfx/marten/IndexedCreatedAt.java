package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * This document type's table has an index on {@code mt_created_at}, which turns that column on: Marten's
 * {@code [IndexedCreatedAt]}. The same as {@code indexCreatedAt()} on the mapping.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface IndexedCreatedAt {
}
