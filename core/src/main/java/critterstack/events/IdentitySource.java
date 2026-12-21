package critterstack.events;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.util.UUID;
import java.util.function.Function;

/**
 * Builds a function reading an aggregate's identity off an event or a stream action: JasperFx's
 * {@code CreateAggregateIdentitySource<TId>}. {@code UUID} reads the stream id, {@code String} the stream key, and a
 * strong-typed id wraps one of them. A strong-typed id is any of:
 * <ul>
 *   <li>a record with one {@code UUID} or {@code String} component;</li>
 *   <li>a Kotlin {@code @JvmInline value class} over one (its {@code box-impl});</li>
 *   <li>a class with a public static {@code of} or {@code from}, or a public constructor, taking one.</li>
 * </ul>
 * The wrapper is found once, by reflection, and invoked through a method handle.
 */
public final class IdentitySource {
    private IdentitySource() {}

    /** The identity source over any source type, given how to read its UUID and its string key. */
    @SuppressWarnings("unchecked")
    public static <S, ID> Function<S, ID> forType(Class<ID> identityType, Function<S, UUID> byId, Function<S, String> byKey) {
        if (identityType == UUID.class) return (Function<S, ID>) byId;
        if (identityType == String.class) return (Function<S, ID>) byKey;
        if (identityType.isPrimitive() || identityType.getPackageName().startsWith("java.")) throw unsupported(identityType);

        var byUuid = findWrapper(identityType, UUID.class);
        if (byUuid != null) return s -> wrap(byUuid, identityType, byId.apply(s));
        var byString = findWrapper(identityType, String.class);
        if (byString != null) return s -> wrap(byString, identityType, byKey.apply(s));
        throw unsupported(identityType);
    }

    private static UnsupportedOperationException unsupported(Class<?> identityType) {
        return new UnsupportedOperationException(identityType.getName()
                + " is not a supported identity type: use UUID, String, or a wrapper of exactly one of them (a record, a Kotlin value class, or a class with of/from or a constructor)");
    }

    /** For events: {@link EventEnvelope#streamId()} or {@link EventEnvelope#streamKey()}. */
    public static <ID> Function<EventEnvelope<?>, ID> forEvents(Class<ID> identityType) {
        return forType(identityType, EventEnvelope::streamId, EventEnvelope::streamKey);
    }

    private static <ID> ID wrap(MethodHandle handle, Class<ID> identityType, Object inner) {
        try {
            return identityType.cast(handle.invoke(inner));
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Could not build " + identityType.getName() + " from " + inner, t);
        }
    }

    private static MethodHandle findWrapper(Class<?> identityType, Class<?> inner) {
        var lookup = MethodHandles.publicLookup();
        try {
            if (identityType.isRecord()) {
                var components = identityType.getRecordComponents();
                if (components.length == 1 && components[0].getType() == inner) {
                    return lookup.findConstructor(identityType, MethodType.methodType(void.class, inner));
                }
                return null;
            }
            for (var name : new String[] {"box-impl", "of", "from"}) {
                try {
                    var method = identityType.getMethod(name, inner);
                    if (Modifier.isStatic(method.getModifiers()) && method.getReturnType() == identityType) {
                        return lookup.unreflect(method);
                    }
                } catch (NoSuchMethodException ignored) {
                    // try the next shape
                }
            }
            var constructor = identityType.getConstructor(inner);
            return lookup.unreflectConstructor(constructor);
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }
}
