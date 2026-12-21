package critterstack.projections;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Unconditional deletes: the JVM counterpart of Marten's {@code DeleteEvent<T>()} in a projection constructor, which
 * KSP cannot see. An event of one of these types deletes the document; no create or apply runs for it.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface DeleteOn {
    Class<?>[] value();
}
