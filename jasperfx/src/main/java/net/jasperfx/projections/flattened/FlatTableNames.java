package net.jasperfx.projections.flattened;

import java.util.List;
import java.util.Locale;

/**
 * The names Marten derives for a flat table projection, as code. A .NET store and a JVM store that share a
 * database share these columns and functions, so each is Marten 10.7.0's text exactly: the functions here are
 * pure and read no locale.
 */
public final class FlatTableNames {
    private static final int NOT_STARTED = 0;
    private static final int UPPER = 1;
    private static final int LOWER_OR_DIGIT = 2;
    private static final int SPACE = 3;

    private FlatTableNames() {
    }

    /**
     * The column a member is written to when the projection names none: each member name of the path in snake
     * case, joined with an underscore ({@code customerName} is {@code customer_name}, {@code address.city} is
     * {@code address_city}). Marten snake-cases the .NET member names, which gives the same text for a member
     * the JVM declares in camel case and .NET in Pascal case.
     */
    public static String columnNameFor(List<String> memberNames) {
        var name = new StringBuilder();
        for (var member : memberNames) {
            if (!name.isEmpty()) name.append('_');
            name.append(snakeCase(member));
        }
        return name.toString();
    }

    /**
     * System.Text.Json's {@code JsonNamingPolicy.SnakeCaseLower}, which Marten names a column with: an
     * underscore before an upper-case letter that follows a lower-case letter or a digit, and before the last
     * letter of an upper-case run when a lower-case letter follows it ({@code XMLReader} is {@code xml_reader},
     * {@code sha512Hash} is {@code sha512_hash}).
     */
    public static String snakeCase(String name) {
        var out = new StringBuilder(name.length() + 4);
        var state = NOT_STARTED;
        for (var i = 0; i < name.length(); i++) {
            var c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (state == LOWER_OR_DIGIT || state == SPACE) {
                    out.append('_');
                } else if (state == UPPER && i + 1 < name.length() && Character.isLowerCase(name.charAt(i + 1))) {
                    out.append('_');
                }
                out.append(Character.toLowerCase(c));
                state = UPPER;
            } else if (Character.isLowerCase(c) || Character.isDigit(c)) {
                if (state == SPACE) out.append('_');
                out.append(c);
                state = LOWER_OR_DIGIT;
            } else if (c == ' ') {
                if (state != NOT_STARTED) state = SPACE;
            } else {
                out.append(c);
                state = NOT_STARTED;
            }
        }
        return out.toString();
    }

    /**
     * The function that writes one event type's values to the table: {@code mt_upsert_<table>_<event>}, both in
     * lower case, the event named as {@link #nameInCode(Class)} names it and {@link #sanitize(String) sanitized}.
     * The function is in the table's schema.
     */
    public static String upsertFunctionName(String tableName, Class<?> eventType) {
        return "mt_upsert_" + tableName.toLowerCase(Locale.ROOT) + "_"
            + sanitize(nameInCode(eventType).toLowerCase(Locale.ROOT));
    }

    /**
     * A class's name as .NET's {@code NameInCode} gives it for the .NET twin: the simple name, and for a nested
     * class the names of the classes around it first, joined with a dot. A generic .NET type carries its type
     * arguments in that name and a JVM class does not, so a generic event class has another function name on
     * each runtime.
     */
    public static String nameInCode(Class<?> type) {
        var simple = type.getSimpleName();
        if (simple.isEmpty()) {
            var binary = type.getName();
            simple = binary.substring(binary.lastIndexOf('.') + 1);
        }
        var enclosing = type.getEnclosingClass();
        return enclosing != null && type.isMemberClass() ? nameInCode(enclosing) + "." + simple : simple;
    }

    /**
     * JasperFx's {@code Sanitize}: each of {@code # < > , . ] [ ` + -} becomes an underscore and every space is
     * removed.
     */
    public static String sanitize(String value) {
        var out = new StringBuilder(value.length());
        for (var i = 0; i < value.length(); i++) {
            var c = value.charAt(i);
            switch (c) {
                case '#', '<', '>', ',', '.', ']', '[', '`', '+', '-' -> out.append('_');
                case ' ' -> { }
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
