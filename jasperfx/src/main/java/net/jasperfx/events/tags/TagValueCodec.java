package net.jasperfx.events.tags;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The one text form of a tag's value, and the types a value may have: JasperFx's {@code TagValueCodec}. The text is
 * what a store keeps in the key of a tag's version, so it never depends on the locale: a UUID in lower case with
 * hyphens, a number in plain digits, a date as {@code yyyy-MM-dd}.
 */
public final class TagValueCodec {
    private static final List<Class<?>> SUPPORTED =
        List.of(String.class, UUID.class, Integer.class, Long.class, Short.class, LocalDate.class);
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern NUMBER = Pattern.compile("-?(0|[1-9]\\d{0,18})");
    private static final Pattern GUID =
        Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private TagValueCodec() {}

    /** {@code String}, {@code UUID}, {@code Integer}, {@code Long}, {@code Short} and {@code LocalDate}. */
    public static List<Class<?>> supportedValueTypes() { return SUPPORTED; }

    /** Whether a tag may wrap the type; a primitive counts as its box. */
    public static boolean isSupportedValueType(Class<?> valueType) {
        return SUPPORTED.contains(TagWrapper.box(Objects.requireNonNull(valueType, "valueType")));
    }

    /**
     * The text of a tag's value.
     *
     * @throws IllegalArgumentException for a date outside the years 1 to 9999, which .NET's dates do not have
     */
    public static String format(Object value) {
        Objects.requireNonNull(value, "value");
        if (value instanceof LocalDate date && (date.getYear() < 1 || date.getYear() > 9999)) {
            throw new IllegalArgumentException("A date tag has to be in the years 1 to 9999.");
        }
        return value.toString();
    }

    /**
     * The value a text stands for.
     *
     * @throws IllegalArgumentException when the type is not supported, or the text is not the canonical text of a
     *     value of it
     */
    public static Object parse(String text, Class<?> valueType) {
        Objects.requireNonNull(text, "text");
        if (!isSupportedValueType(valueType)) {
            throw new IllegalArgumentException(valueType.getName() + " is not a supported tag value type. Supported: " + supportedTypeNames());
        }
        var value = tryParse(text, valueType);
        if (value != null) return value;
        throw new IllegalArgumentException("'" + text + "' is not the canonical text of a " + valueType.getName() + " tag value"
            + (valueType == LocalDate.class ? " (yyyy-MM-dd)" : ""));
    }

    /** As {@link #parse}, with null for a text that stands for no value of the type and for a type that is not supported. */
    public static Object tryParse(String text, Class<?> valueType) {
        if (text == null) return null;
        var type = TagWrapper.box(valueType);
        if (type == String.class) return text;
        try {
            if (type == UUID.class) return GUID.matcher(text).matches() ? UUID.fromString(text) : null;
            if (type == LocalDate.class) return DATE.matcher(text).matches() && !text.startsWith("0000") ? LocalDate.parse(text) : null;
            if (!NUMBER.matcher(text).matches()) return null;
            if (type == Integer.class) return Integer.valueOf(text);
            if (type == Long.class) return Long.valueOf(text);
            if (type == Short.class) return Short.valueOf(text);
        } catch (NumberFormatException | DateTimeException e) {
            return null;
        }
        return null;
    }

    /** The supported types by name, for a message. */
    public static String supportedTypeNames() {
        return String.join(", ", SUPPORTED.stream().map(Class::getSimpleName).toList());
    }
}
