package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The schema of this document type's table, in place of the store's: Marten's {@code [DatabaseSchemaName]}.
 * Lower-cased, as Marten does. {@code document(type, m -> m.databaseSchemaName(...))} in the store's options wins
 * over it.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface DatabaseSchemaName {
    String value();
}
