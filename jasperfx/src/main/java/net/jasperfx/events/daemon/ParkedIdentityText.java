package net.jasperfx.events.daemon;

import java.util.Objects;
import java.util.UUID;
import net.jasperfx.events.StrongTypedIds;

/**
 * The text a parked identity is stored as, and its way back. The forms and the type names are JasperFx's, so a
 * row either runtime parks is read by the other: a {@code UUID} as its 36 characters, a number in digits, and
 * the type as {@code guid}, {@code string}, {@code int} or {@code long}.
 */
public final class ParkedIdentityText {
    private ParkedIdentityText() {
    }

    /**
     * The simple value of an identity: itself, or what a strong-typed identifier wraps.
     *
     * @throws IllegalArgumentException for a value that is neither
     */
    public static Object unwrap(Object identity) {
        Objects.requireNonNull(identity, "identity");
        var simple = StrongTypedIds.tryUnwrap(identity);
        if (simple == null) throw notAnIdentity(identity.getClass());
        return simple;
    }

    public static String format(Object identity) {
        return unwrap(identity).toString();
    }

    public static String typeNameOf(Object identity) {
        return switch (unwrap(identity)) {
            case UUID ignored -> "guid";
            case String ignored -> "string";
            case Integer ignored -> "int";
            case Long ignored -> "long";
            case Object other -> throw notAnIdentity(other.getClass());
        };
    }

    /** The identity of a type, read from its text. */
    public static <ID> ID parse(String text, Class<ID> identityType) {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(identityType, "identityType");

        var simpleType = StrongTypedIds.simpleTypeOf(identityType);
        if (simpleType == null) throw notAnIdentity(identityType);

        Object simple;
        if (simpleType == UUID.class) {
            simple = UUID.fromString(text);
        } else if (simpleType == String.class) {
            simple = text;
        } else if (simpleType == Integer.class) {
            simple = Integer.parseInt(text);
        } else {
            simple = Long.parseLong(text);
        }

        return StrongTypedIds.wrap(identityType, simple);
    }

    private static IllegalArgumentException notAnIdentity(Class<?> type) {
        return new IllegalArgumentException(type.getName() + " is not an identity a parked row can hold.");
    }
}
