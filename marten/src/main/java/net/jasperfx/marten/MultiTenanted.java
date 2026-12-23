package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * This document type is stored with conjoined tenancy: a {@code tenant_id} column that leads the primary key, so
 * the same id is a different document in each tenant. Marten's {@code [MultiTenanted]}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface MultiTenanted {
}
