package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The name this document type's table is derived from, in place of the type's simple name: the table is
 * {@code mt_doc_<value>}. Marten's {@code [DocumentAlias]}.
 *
 * <p>Read from the document class itself, not from a superclass: two types sharing an alias would share a table.
 * {@code document(type, m -> m.alias(...))} in the store's options wins over it.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface DocumentAlias {
    String value();
}
