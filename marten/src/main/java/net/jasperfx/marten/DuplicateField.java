package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import net.jasperfx.weasel.tables.IndexMethod;
import net.jasperfx.weasel.tables.SortOrder;

/**
 * This member is kept in a column of its own beside the stored document, with an index on it: Marten's
 * {@code [DuplicateField]}. Every write of a document fills the column from the document.
 *
 * <p>The column is named for the name the member is stored under, split at its capitals and joined by {@code _}
 * ({@code userName} is {@code user_name}), and its type is the one Marten gives the member's .NET twin. The index is
 * named {@code <table>_idx_<column>} unless {@link #indexName()} names it.
 *
 * <p>Marten's attribute also has {@code DbType}, the Npgsql parameter type, which has no meaning here and is not
 * ported: the value is bound as the column's type.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface DuplicateField {
    /**
     * The column's type in place of the one the member's type gives: Marten's {@code PgType}. This is SQL, written
     * into the table's definition as it is. Empty for the member's own type.
     */
    String pgType() default "";

    /** The column is {@code NOT NULL}: Marten's {@code NotNull}. */
    boolean notNull() default false;

    /** The access method of the column's index: Marten's {@code IndexMethod}. */
    IndexMethod indexMethod() default IndexMethod.BTREE;

    /** The name of the column's index: Marten's {@code IndexName}. Empty for the derived name. */
    String indexName() default "";

    /** The sort order of the column's index: Marten's {@code IndexSortOrder}. */
    SortOrder indexSortOrder() default SortOrder.ASC;
}
