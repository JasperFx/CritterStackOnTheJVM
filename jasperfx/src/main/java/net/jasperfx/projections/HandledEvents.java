package net.jasperfx.projections;

import net.jasperfx.internal.EventBaseType;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Q4: which events does a hand-written {@code evolve} handle, without reading its body? Resolved once per projection
 * type, at registration:
 * <ol>
 *   <li>a sealed event base type {@code E} on {@link SingleStreamProjection}: its permitted subclasses, recursively
 *       (Java {@code sealed} and Kotlin {@code sealed} both record them in the class file);</li>
 *   <li>else {@link Handles} on the projection;</li>
 *   <li>else empty: every event.</li>
 * </ol>
 */
public final class HandledEvents {
    private HandledEvents() {}

    public static Set<Class<?>> of(Class<?> projectionType) {
        Class<?> base = EventBaseType.declaredBy(projectionType);
        if (base != null && base.isSealed()) {
            Set<Class<?>> out = new LinkedHashSet<>();
            collectLeaves(base, out);
            return Set.copyOf(out);
        }
        Handles h = projectionType.getAnnotation(Handles.class);
        if (h != null) return Set.of(h.value());
        return Set.of();
    }

    private static void collectLeaves(Class<?> c, Set<Class<?>> out) {
        if (c.isSealed()) {
            for (Class<?> p : c.getPermittedSubclasses()) collectLeaves(p, out);
        } else if (!c.isInterface() && !java.lang.reflect.Modifier.isAbstract(c.getModifiers())) {
            out.add(c);
        }
    }
}
