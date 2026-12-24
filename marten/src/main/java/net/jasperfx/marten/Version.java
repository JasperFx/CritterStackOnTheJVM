package net.jasperfx.marten;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The member that holds the document's version: Marten's {@code [Version]}. Its type says which kind.
 *
 * <ul>
 * <li>A {@code UUID}: the document is stored with optimistic concurrency. The store reads the Guid version into the
 * member at a load, and a write goes through only while the stored version is still the one the member holds.</li>
 * <li>A {@code long} or an {@code int}: the document is stored with numeric revisions. 0 writes the next revision;
 * any other value is written as it is, and only over a lower stored one. A {@code long} member is kept in a
 * {@code bigint} column (Marten's {@code ILongVersioned}), an {@code int} member in an {@code integer} column
 * (Marten's {@code IRevisioned}).</li>
 * </ul>
 *
 * After a save the store writes the new version onto a settable member (a Kotlin {@code var}, a Java setter, a public
 * field). A read-only member (a record component, a Kotlin {@code val}) is given its value through the constructor
 * when the document is loaded, and is not changed by a save.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.METHOD, ElementType.RECORD_COMPONENT})
public @interface Version {
}
