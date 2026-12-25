package net.jasperfx.projections;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A method named like a handler that is not one, or a member named {@code version} that does not hold a snapshot's
 * version ({@code [JasperFxIgnore]}).
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR, ElementType.FIELD})
public @interface Ignore {
}
