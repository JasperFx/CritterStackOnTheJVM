package critterstack.events;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Event type aliases from classes: JasperFx's {@code EventTypeExtensions}. The classic alias is the snake-cased simple
 * class name ({@code InvoiceIssued} → {@code invoice_issued}), which is what Marten writes to the {@code type} column,
 * so a JVM store and a .NET store agree on the alias for the same event name. {@link EventTypeName} and
 * {@link EventRegistry#mapEventType} decouple the alias from the class name.
 *
 * <p>Generic event types are not distinguished: the JVM erases {@code Foo<String>} to {@code Foo}.</p>
 */
public final class EventTypeNames {
    private static final Pattern INNER = Pattern.compile("(\\P{Ll})(\\P{Ll}\\p{Ll})");
    private static final Pattern OUTER = Pattern.compile("(\\p{Ll})(\\P{Ll})");

    private EventTypeNames() {}

    /** The alias in the given style. */
    public static String forType(Class<?> eventType, EventNamingStyle style) {
        return switch (style) {
            case CLASSIC_TYPE_NAME -> forType(eventType);
            case SMARTER_TYPE_NAME -> smarter(eventType);
            case FULL_TYPE_NAME -> eventType.getCanonicalName() != null ? eventType.getCanonicalName() : eventType.getName();
        };
    }

    /** The classic alias: the snake-cased simple name. {@code @EventTypeName} is not consulted here; the registry does that. */
    public static String forType(Class<?> eventType) {
        return toTableAlias(eventType.getSimpleName());
    }

    /** The smarter alias: a member class gets its outer class's alias as a prefix. */
    public static String smarter(Class<?> eventType) {
        var outer = eventType.getEnclosingClass();
        if (outer != null && eventType.isMemberClass()) {
            return forType(outer) + "." + toTableAlias(eventType.getSimpleName());
        }
        return forType(eventType);
    }

    public static String withSuffix(String eventTypeName, String suffix) {
        return eventTypeName + "_" + suffix;
    }

    public static String withSuffix(Class<?> eventType, String suffix) {
        return withSuffix(forType(eventType), suffix);
    }

    public static String withSchemaVersion(Class<?> eventType, int schemaVersion) {
        return withSuffix(eventType, "v" + Integer.toUnsignedString(schemaVersion));
    }

    public static String withSchemaVersion(String eventTypeName, int schemaVersion) {
        return withSuffix(eventTypeName, "v" + Integer.toUnsignedString(schemaVersion));
    }

    /** JasperFx's {@code SplitPascalCase}: {@code "PascalCaseString"} → {@code "Pascal Case String"}. */
    public static String splitPascalCase(String name) {
        return OUTER.matcher(INNER.matcher(name).replaceAll("$1 $2")).replaceAll("$1 $2");
    }

    /** JasperFx's {@code ToTableAlias}: {@code "InvoiceIssued"} → {@code "invoice_issued"}, culture-invariant. */
    public static String toTableAlias(String name) {
        return splitPascalCase(name).toLowerCase(Locale.ROOT).replace(" ", "_");
    }
}
