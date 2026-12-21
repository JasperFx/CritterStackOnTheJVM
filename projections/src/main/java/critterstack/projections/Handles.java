package critterstack.projections;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares the event types an explicit {@code evolve} handles, so the store can filter the events it loads without
 * reading the method body (spike 3, Q4). Not needed when the projection names a sealed event base type, and never
 * needed for conventional methods: those are found at compile time. On a self-aggregating type it may sit on the
 * {@code evolve} method itself.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Handles {
    Class<?>[] value();
}
