package net.jasperfx.events;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.UUID;

/**
 * Reads the value out of a strong-typed identifier and builds one from a value: the JVM's stand-in for JasperFx's
 * {@code ValueTypeInfo} and {@code StrongTypedIdResolver} where the projection model needs them.
 *
 * <p>A simple identity is a {@link UUID}, a {@link String}, an {@code int} or a {@code long}. A strong-typed
 * identifier wraps exactly one of them, in one of the shapes {@link IdentitySource} takes:
 * <ul>
 *   <li>a record with one component;</li>
 *   <li>a Kotlin {@code @JvmInline value class} (its {@code box-impl} and {@code unbox-impl});</li>
 *   <li>a class with a public static {@code of} or {@code from}, or a public constructor, taking the value, and a
 *       public {@code value()}, {@code getValue()}, {@code id()} or {@code getId()} returning it.</li>
 * </ul>
 * Nothing is cached here: a caller that reads many identifiers of one type resolves the type once and keeps what
 * it found.
 */
public final class StrongTypedIds {
    private StrongTypedIds() {
    }

    /** Whether the type is one of the four simple identity types, boxed or not. */
    public static boolean isSimple(Class<?> type) {
        return type == UUID.class || type == String.class || type == Integer.class || type == int.class
            || type == Long.class || type == long.class;
    }

    /**
     * The simple type an identity type is or wraps ({@code UUID}, {@code String}, {@code Integer} or
     * {@code Long}), or null when it is neither.
     */
    public static Class<?> simpleTypeOf(Class<?> identityType) {
        if (isSimple(identityType)) return box(identityType);
        var accessor = accessorOf(identityType);
        return accessor == null ? null : box(accessor.getReturnType());
    }

    /**
     * The simple value of an identity: the identity itself when it is simple, the value it wraps when it is a
     * strong-typed identifier, and null when it is neither.
     */
    public static Object tryUnwrap(Object identity) {
        if (identity == null) return null;
        if (isSimple(identity.getClass())) return identity;
        var accessor = accessorOf(identity.getClass());
        if (accessor == null) return null;
        try {
            return accessor.invoke(identity);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not read the value of " + identity.getClass().getName(), e);
        }
    }

    /**
     * The strong-typed identifier of a simple value, or the value itself when the identity type is simple.
     *
     * @throws IllegalArgumentException when the type wraps no simple type, or another one than the value's
     */
    public static <ID> ID wrap(Class<ID> identityType, Object simpleValue) {
        if (isSimple(identityType)) {
            if (box(identityType) != simpleValue.getClass()) {
                throw new IllegalArgumentException(
                    "A " + simpleValue.getClass().getName() + " is not a " + identityType.getName());
            }
            @SuppressWarnings("unchecked") var same = (ID) simpleValue;
            return same;
        }

        var inner = simpleTypeOf(identityType);
        if (inner == null || inner != simpleValue.getClass()) {
            throw new IllegalArgumentException(identityType.getName() + " does not wrap a " + simpleValue.getClass().getName());
        }

        try {
            if (identityType.isRecord() && identityType.getRecordComponents().length == 1) {
                // a record is built through its canonical constructor, which is as visible as the record
                var canonical = identityType.getDeclaredConstructor(identityType.getRecordComponents()[0].getType());
                canonical.trySetAccessible();
                return canonical.newInstance(simpleValue);
            }

            for (var parameter : new Class<?>[] {inner, unbox(inner)}) {
                for (var name : List.of("box-impl", "of", "from")) {
                    try {
                        var method = identityType.getMethod(name, parameter);
                        if (Modifier.isStatic(method.getModifiers()) && method.getReturnType() == identityType) {
                            return identityType.cast(method.invoke(null, simpleValue));
                        }
                    } catch (NoSuchMethodException ignored) {
                        // the next shape
                    }
                }
                try {
                    return identityType.getConstructor(parameter).newInstance(simpleValue);
                } catch (NoSuchMethodException ignored) {
                    // the next parameter type
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Could not build " + identityType.getName(), e);
        }

        throw new IllegalArgumentException(
            identityType.getName() + " has no public of, from or constructor taking a " + inner.getName());
    }

    private static Method accessorOf(Class<?> type) {
        if (type.isPrimitive() || type.isArray() || type.isEnum() || type.getPackageName().startsWith("java.")) return null;

        if (type.isRecord()) {
            var components = type.getRecordComponents();
            if (components.length != 1 || !isSimple(components[0].getType())) return null;
            return accessible(components[0].getAccessor());
        }

        for (var name : List.of("unbox-impl", "value", "getValue", "id", "getId")) {
            try {
                var method = type.getMethod(name);
                if (!Modifier.isStatic(method.getModifiers()) && isSimple(method.getReturnType())) return accessible(method);
            } catch (NoSuchMethodException ignored) {
                // the next name
            }
        }

        return null;
    }

    private static Method accessible(Method method) {
        try {
            method.setAccessible(true);
        } catch (RuntimeException ignored) {
            // a public method of a public class needs nothing; anything else fails at the call with its reason
        }
        return method;
    }

    private static Class<?> box(Class<?> type) {
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        return type;
    }

    private static Class<?> unbox(Class<?> type) {
        if (type == Integer.class) return int.class;
        if (type == Long.class) return long.class;
        return type;
    }
}
