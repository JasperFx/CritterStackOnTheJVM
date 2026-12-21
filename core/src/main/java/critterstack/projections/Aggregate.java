package critterstack.projections;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a self-aggregating type for the KSP processor. Optional: a type with an identity and conventional methods is
 * found from its declaration anyway. It stands in for Marten's {@code Snapshot<T>()} call site, which KSP cannot see:
 * a marked type with no usable handler is reported instead of silently skipped.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Aggregate {
}
