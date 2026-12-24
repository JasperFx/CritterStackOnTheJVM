package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The HiLo settings of this document type's {@code int} or {@code long} id: Marten's {@code [HiloSequence]}. They
 * replace the store's {@link StoreOptions#getHiloSequenceDefaults() defaults} as a whole for this type, as in Marten:
 * what is not named here is Marten's default, not the store's.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface HiloSequence {
    /** How many ids one reserved block holds: Marten's {@code MaxLo}, and Marten's default. */
    int maxLo() default 1000;

    /**
     * The name the sequence's row is stored under in {@code mt_hilo}, in place of the class's simple name: Marten's
     * {@code SequenceName}. Empty for the default.
     */
    String sequenceName() default "";
}
