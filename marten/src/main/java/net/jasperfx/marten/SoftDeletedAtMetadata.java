package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The member that holds when the document was soft-deleted, read from {@code mt_deleted_at}: Marten's
 * {@code [SoftDeletedAtMetadata]}, and the {@code DeletedAt} of its {@code ISoftDeleted}. An {@code Instant} or an
 * {@code OffsetDateTime}, null for a document that is not deleted, on a soft-deleted type ({@link SoftDeleted}).
 *
 * A settable member (a Kotlin {@code var}, a Java setter, a public field) is set after the document is built; a read-only
 * one (a record component, a Kotlin {@code val}) is given the value through the constructor.
 * {@code session.delete(document)} sets a settable member to the current time when it queues the delete.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface SoftDeletedAtMetadata {
}
