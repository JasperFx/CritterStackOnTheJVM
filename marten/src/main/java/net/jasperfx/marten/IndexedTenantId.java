package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * This document type's table has an index on {@code tenant_id}: Marten's {@code [IndexedTenantId]}. The same as
 * {@code indexTenantId()} on the mapping. It does nothing for a type that is not multi-tenanted, as in Marten.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface IndexedTenantId {
}
