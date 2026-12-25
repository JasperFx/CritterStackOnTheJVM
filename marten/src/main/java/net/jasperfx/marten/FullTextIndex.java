package net.jasperfx.marten;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A full-text index, declared on the document class or on its members: Marten's {@code [FullTextIndex]} (#42).
 *
 * <p>On the class it indexes the whole document, {@code to_tsvector('english', data)}, as
 * {@code fullTextIndex(regConfig)} does. On a member it indexes that member's text. The annotated members that carry
 * the same {@link #indexName()}, or with no name the same {@link #regConfig()}, make one index together, in the order
 * the class declares them: Marten's grouping.
 *
 * <p>The name is Marten's: {@code <table>_idx_fts}, or {@code <table>_<regConfig>_idx_fts} when the configuration is
 * not {@code english}, unless {@link #indexName()} gives one, which is taken as it is written.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface FullTextIndex {
    /** The PostgreSQL text search configuration: Marten's {@code RegConfig}. */
    String regConfig() default "english";

    /** The index's name, in place of the derived one: Marten's {@code IndexName}. Empty for the derived name. */
    String indexName() default "";
}
