package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import net.jasperfx.weasel.tables.IndexMethod;

/**
 * This member is unique among the stored documents of its type: Marten's {@code [UniqueIndex]}, by default a unique
 * index computed from the member, named {@code <table>_uidx_<member>}.
 *
 * <p>Members that give the same {@link #indexName()} make one index together, over all of them in the order they are
 * declared, and the settings of the first are the index's. A member that names no index is an index by itself.
 *
 * <p>A write the index refuses fails the save with a {@code DocumentAlreadyExistsException}, as in Marten.
 *
 * <p>Marten's attribute also has {@code IsConcurrent}, which Marten 10.7.0 reads nowhere; it is not here. A unique
 * index built concurrently is declared on the mapping: {@code index("email", i -> { i.setUnique(true);
 * i.setConcurrent(true); })}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface UniqueIndex {
    /**
     * What the index is over: the member as it is read out of the stored document, or the member's own column, which
     * makes the member a duplicated field. Marten's {@code IndexType}. Over columns the index is named
     * {@code <table>_idx_<columns joined by _>}.
     */
    UniqueIndexType indexType() default UniqueIndexType.COMPUTED;

    /** Unique across every tenant, or within a tenant: Marten's {@code TenancyScope}. */
    TenancyScope tenancyScope() default TenancyScope.GLOBAL;

    /** The index's access method: Marten's {@code IndexMethod}. */
    IndexMethod indexMethod() default IndexMethod.BTREE;

    /** The index's name, and what groups members into one index: Marten's {@code IndexName}. Empty for the derived name. */
    String indexName() default "";
}
