package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * This document type is stored once for every tenant, whatever a policy says for all documents: Marten's
 * {@code [SingleTenanted]}. It is what exempts a type from
 * {@link StoreOptions.Builder#allDocumentsAreMultiTenanted()}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface SingleTenanted {
}
