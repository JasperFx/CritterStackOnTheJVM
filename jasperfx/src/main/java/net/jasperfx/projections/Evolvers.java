package net.jasperfx.projections;

import net.jasperfx.events.EventEnvelope;
import net.jasperfx.internal.EventBaseType;

import java.util.Set;

/**
 * Finds the evolver for a projection or aggregate type, once, at registration. A type with conventional methods has a
 * KSP-generated evolver named {@code <Type>Evolver} in the same package (the naming convention is the whole lookup:
 * one {@code Class.forName}, no classpath scan). A {@link SingleStreamProjection} subclass is adapted directly.
 */
public final class Evolvers {
    private Evolvers() {}

    // Process-wide and derived from the class alone, so a ClassValue (#27): the value lives and dies with its class,
    // where a static map would pin every aggregate's class loader. A type with no evolver throws and caches nothing.
    // shared-state: derived from the aggregate class alone, so the same for every store; a ClassValue is collected with its class
    private static final ClassValue<Evolver<?>> CACHE = new ClassValue<>() {
        @Override
        protected Evolver<?> computeValue(Class<?> type) {
            return generated(type, null);
        }
    };

    @SuppressWarnings("unchecked")
    public static <S> Evolver<S> forAggregate(Class<S> aggregateType) {
        return (Evolver<S>) CACHE.get(aggregateType);
    }

    /** For a projection instance: generated (conventional methods) or adapted (hand-written evolve). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <S> Evolver<S> forProjection(Object projection) {
        Class<?> type = projection.getClass();
        Evolver<?> g = generatedOrNull(type, projection);
        if (g != null) return (Evolver<S>) g;
        if (projection instanceof SingleStreamProjection p) return new Explicit<>(p, HandledEvents.of(type), EventBaseType.of(type));
        throw new IllegalArgumentException(type.getName() + " has neither conventional methods (no generated "
                + type.getName() + "Evolver; is the KSP processor applied?) nor an evolve override");
    }

    private static Evolver<?> generated(Class<?> type, Object instance) {
        Evolver<?> e = generatedOrNull(type, instance);
        if (e == null) throw new IllegalArgumentException("No generated evolver " + generatedName(type)
                + ": is the jasperfx-ksp processor applied to the module that declares " + type.getName() + "?");
        return e;
    }

    private static String generatedName(Class<?> type) {
        String pkg = type.getPackageName();
        String simple = type.getName().substring(pkg.isEmpty() ? 0 : pkg.length() + 1).replace('$', '_');
        return (pkg.isEmpty() ? "" : pkg + ".") + simple + "Evolver";
    }

    /**
     * The generated evolver object for a type, sync or async, for language bindings (the Kotlin module's
     * {@code SuspendEvolver} lookup). Null when there is none.
     */
    public static Object generatedFor(Class<?> type, Object instance) {
        try {
            Class<?> g = Class.forName(generatedName(type), true, type.getClassLoader());
            return instance == null ? g.getDeclaredConstructor().newInstance() : g.getDeclaredConstructor(type).newInstance(instance);
        } catch (ClassNotFoundException e) {
            return null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot instantiate " + generatedName(type), e);
        }
    }

    private static Evolver<?> generatedOrNull(Class<?> type, Object instance) {
        try {
            Class<?> g = Class.forName(generatedName(type), true, type.getClassLoader());
            if (instance == null) return (Evolver<?>) g.getDeclaredConstructor().newInstance();
            return (Evolver<?>) g.getDeclaredConstructor(type).newInstance(instance);
        } catch (ClassNotFoundException e) {
            return null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot instantiate " + generatedName(type), e);
        }
    }

    /** Adapts a hand-written evolve. An event that is not one of its base type is skipped: the snapshot stays as it was. */
    static final class Explicit<S, ID> implements Evolver<S> {
        private final SingleStreamProjection<S, ID, Object> projection;
        private final Set<Class<?>> handled;
        private final EventBaseType baseType;

        Explicit(SingleStreamProjection<S, ID, Object> projection, Set<Class<?>> handled, EventBaseType baseType) {
            this.projection = projection;
            this.handled = handled;
            this.baseType = baseType;
        }

        @Override
        @SuppressWarnings("unchecked")
        public S evolve(S snapshot, Object id, EventEnvelope<?> event) {
            if (!baseType.includes(event)) return snapshot;
            return projection.evolve(snapshot, (ID) id, (EventEnvelope<Object>) event);
        }

        @Override
        public Set<Class<?>> handledEventTypes() {
            return handled;
        }
    }
}
