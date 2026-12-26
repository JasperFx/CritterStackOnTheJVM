package net.jasperfx.projections;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The version of a projection's definition, on the projection class or on the document class of an
 * aggregation. JasperFx's {@code [ProjectionVersion]}. A version other than 1 is a shard of its own.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ProjectionVersion {
    int value();
}
