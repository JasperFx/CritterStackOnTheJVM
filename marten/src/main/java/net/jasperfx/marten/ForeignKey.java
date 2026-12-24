package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * This member holds the id of a document of another type, and the database enforces it: Marten's
 * {@code [ForeignKey(typeof(T))]}. The member is kept in a column of its own (a duplicated field, see
 * {@link DuplicateField}) with an index on it, and the column has a foreign key to the other type's table. The member
 * that is the document's id is used as it is.
 *
 * <p>The key is named {@code <table>_<column>_fkey}. To set its cascade actions or its name, declare it on the
 * mapping instead: {@code foreignKey(member, type, key -> …)}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface ForeignKey {
    /** The document type the member holds the id of. The document's own type for a key to itself. */
    Class<?> value();
}
