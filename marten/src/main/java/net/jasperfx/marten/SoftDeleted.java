package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * This document type is soft-deleted: Marten's {@code [SoftDeleted]}. {@code session.delete} marks the row
 * ({@code mt_deleted}, with the time in {@code mt_deleted_at}) and leaves it in the table;
 * {@code session.hardDelete} removes it. Storing a soft-deleted document again brings it back.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface SoftDeleted {
    /** Add Marten's index on {@code mt_deleted_at} for the deleted rows: {@code [SoftDeleted(Indexed = true)]}. */
    boolean indexed() default false;
}
