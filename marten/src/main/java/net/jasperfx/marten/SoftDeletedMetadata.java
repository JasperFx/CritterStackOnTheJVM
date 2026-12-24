package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The member that says whether the document is soft-deleted, read from {@code mt_deleted}: Marten's
 * {@code [SoftDeletedMetadata]}, and the {@code Deleted} of its {@code ISoftDeleted}. A {@code boolean}, on a
 * soft-deleted type ({@link SoftDeleted}); on any other type the mapping is refused.
 *
 * A settable member (a Kotlin {@code var}, a Java setter, a public field) is set after the document is built; a read-only
 * one (a record component, a Kotlin {@code val}) is given the value through the constructor.
 * {@code session.delete(document)} sets a settable member to true when it queues the delete.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface SoftDeletedMetadata {
}
