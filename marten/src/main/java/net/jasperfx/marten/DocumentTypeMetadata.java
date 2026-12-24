package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The member a load reads {@code mt_doc_type} into, the alias of the document's class in its hierarchy: Marten's
 * {@code [DocumentTypeMetadata]}. A {@code String}, on a type with sub-classes; on any other type the mapping is
 * refused.
 *
 * A settable member (a Kotlin {@code var}, a Java setter, a public field) is set after the document is built; a read-only
 * one (a record component, a Kotlin {@code val}) is given the value through the constructor.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface DocumentTypeMetadata {
}
