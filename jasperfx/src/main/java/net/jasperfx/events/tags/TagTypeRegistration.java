package net.jasperfx.events.tags;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import net.jasperfx.events.EventTypeNames;

/**
 * A strong-typed identifier registered as a tag type: JasperFx's {@code ITagTypeRegistration} and its factory. A tag
 * type wraps one value, and a store keeps the values of its tags in a table of their own, named by {@link #tableSuffix}.
 *
 * <p>{@link #create} finds the wrapped value itself: a record with one component, or a class with one field, a Kotlin
 * {@code value class} included. {@link #fromUnwrapper} takes any type and is told how to read it.
 */
public final class TagTypeRegistration {
    private final Class<?> tagType;
    private final Class<?> simpleType;
    private final String tableSuffix;
    private final Function<Object, Object> unwrapper;
    private final Function<Object, Object> wrapper;
    private volatile Class<?> aggregateType;
    private volatile boolean streamIdentity;
    private volatile boolean primaryStreamIdentity;

    private TagTypeRegistration(Class<?> tagType, Class<?> simpleType, String tableSuffix,
                                Function<Object, Object> unwrapper, Function<Object, Object> wrapper) {
        this.tagType = tagType;
        this.simpleType = simpleType;
        this.tableSuffix = usableSuffix(tableSuffix) == null ? defaultTableSuffix(tagType) : tableSuffix;
        this.unwrapper = unwrapper;
        this.wrapper = wrapper;
    }

    /** With the tag type's snake-cased simple name as its suffix: {@code StudentId} is {@code student_id}. */
    public static TagTypeRegistration create(Class<?> tagType) {
        return create(tagType, null);
    }

    /**
     * Reads what the type wraps by reflection.
     *
     * @param tableSuffix null for the default
     * @throws IllegalArgumentException when the type wraps no single value, or the suffix is blank
     */
    public static TagTypeRegistration create(Class<?> tagType, String tableSuffix) {
        var wrapper = TagWrapper.of(Objects.requireNonNull(tagType, "tagType"));
        usableSuffix(tableSuffix);
        if (wrapper == null) {
            throw new IllegalArgumentException("The tag type " + tagType.getName() + " could not be read as a strong-typed identifier: "
                + "it is no record with one component and no class with one field. Name the value and how to read it instead:\n\n    "
                + registrationLine(tagType, tableSuffix, null));
        }
        return new TagTypeRegistration(tagType, wrapper.simpleType(), tableSuffix, wrapper.unwrap(), wrapper.wrap());
    }

    /** As {@link #fromUnwrapper(Class, Class, Function, String)} with the default suffix. */
    public static <TAG, V> TagTypeRegistration fromUnwrapper(Class<TAG> tagType, Class<V> valueType, Function<? super TAG, ? extends V> unwrapper) {
        return fromUnwrapper(tagType, valueType, unwrapper, null);
    }

    /**
     * With an explicit read of the tag's value, for a type of any shape. A tag of a type that wraps no single value
     * can be written and queried by, and not be read back from the store.
     */
    public static <TAG, V> TagTypeRegistration fromUnwrapper(Class<TAG> tagType, Class<V> valueType,
                                                             Function<? super TAG, ? extends V> unwrapper, String tableSuffix) {
        Objects.requireNonNull(tagType, "tagType");
        Objects.requireNonNull(valueType, "valueType");
        Objects.requireNonNull(unwrapper, "unwrapper");
        var simpleType = TagWrapper.box(valueType);
        var shape = TagWrapper.of(tagType);
        var wrap = shape != null && shape.simpleType() == simpleType ? shape.wrap() : null;
        return new TagTypeRegistration(tagType, simpleType, tableSuffix, tag -> unwrapper.apply(tagType.cast(tag)), wrap);
    }

    /** A registration with the same settings that changes apart from this one. */
    public TagTypeRegistration copy() {
        var copy = new TagTypeRegistration(tagType, simpleType, tableSuffix, unwrapper, wrapper);
        copy.aggregateType = aggregateType;
        copy.streamIdentity = streamIdentity;
        copy.primaryStreamIdentity = primaryStreamIdentity;
        return copy;
    }

    /** The identifier type. */
    public Class<?> tagType() { return tagType; }

    /** The type of the value it wraps, boxed. */
    public Class<?> simpleType() { return simpleType; }

    /** What names the tag's table. */
    public String tableSuffix() { return tableSuffix; }

    /** The aggregate the tag's value is the stream id of, or null. */
    public Class<?> aggregateType() { return aggregateType; }

    /** The value a tag wraps. */
    public Object extractValue(Object tag) { return unwrapper.apply(tag); }

    /** Whether {@link #wrap} can build a tag from its value. */
    public boolean canWrap() { return wrapper != null; }

    /**
     * The tag of a value read back from the store.
     *
     * @throws IllegalStateException when the type has no constructor that takes the value alone
     */
    public Object wrap(Object value) {
        if (wrapper == null) {
            throw new IllegalStateException("A " + tagType.getName() + " tag cannot be built from its stored value: the type has to wrap "
                + "exactly one " + simpleType.getSimpleName() + " and have a constructor that takes it alone.");
        }
        return wrapper.apply(value);
    }

    /**
     * Names the aggregate whose streams the tag's value identifies: an event appended through a boundary with this
     * tag goes to that stream.
     */
    public TagTypeRegistration forAggregate(Class<?> aggregateType) {
        this.aggregateType = aggregateType;
        return this;
    }

    /** As {@link #asStreamIdentity(boolean)}, not primary. */
    public TagTypeRegistration asStreamIdentity() { return asStreamIdentity(false); }

    /**
     * Declares that the tag <b>is</b> a stream's identity: an event appended through a boundary whose tag of this type
     * names one value goes to the stream of that value.
     *
     * @param primary whether this tag type wins when an event carries several that are stream identities; without a
     *     single primary among them the event is refused ({@link net.jasperfx.events.AmbiguousTagStreamException})
     * @throws IllegalStateException when the tag wraps neither a {@code UUID} nor a {@code String}
     */
    public TagTypeRegistration asStreamIdentity(boolean primary) {
        if (simpleType != UUID.class && simpleType != String.class) {
            throw new IllegalStateException("The tag type " + tagType.getName() + " wraps " + simpleType.getName()
                + ", which can't key an event stream, so it can't be a stream identity. Only a tag wrapping a UUID, or a String on a "
                + "store with string stream identity, can be one. Keep it a plain tag, and project its documents by the tag.");
        }
        streamIdentity = true;
        // Never unset: a later asStreamIdentity() does not demote a primary declared earlier
        if (primary) primaryStreamIdentity = true;
        return this;
    }

    public boolean isStreamIdentity() { return streamIdentity; }

    public boolean isPrimaryStreamIdentity() { return primaryStreamIdentity; }

    // ------------------------------------------------------------------ tag types by name

    /**
     * The registration a name refers to, or null: the tag type's simple name first, over every registration, then the
     * table suffix, whatever the case of either.
     */
    public static TagTypeRegistration findByTagName(Iterable<TagTypeRegistration> registrations, String tagName) {
        Objects.requireNonNull(tagName, "tagName");
        for (var registration : registrations) if (registration.tagType.getSimpleName().equalsIgnoreCase(tagName)) return registration;
        for (var registration : registrations) if (registration.tableSuffix.equalsIgnoreCase(tagName)) return registration;
        return null;
    }

    /**
     * As {@link #findByTagName}, but refuses a name no tag type has.
     *
     * @throws IllegalArgumentException naming the registered tag types
     */
    public static TagTypeRegistration requireByTagName(Iterable<TagTypeRegistration> registrations, String tagName) {
        var found = findByTagName(registrations, tagName);
        if (found != null) return found;
        var known = new java.util.StringJoiner(", ");
        for (var registration : registrations) known.add(registration.tagType.getSimpleName() + " (\"" + registration.tableSuffix + "\")");
        throw new IllegalArgumentException("Tag type '" + tagName + "' is not registered on this event store. Registered tag types: " + known);
    }

    // ------------------------------------------------------------------ for messages

    /** The explicit registration of a tag type as a line of code, for a message to hand back. */
    public static String registrationLine(Class<?> tagType, String tableSuffix, Class<?> aggregateType) {
        var shape = TagWrapper.of(tagType);
        var name = tagType.getSimpleName();
        var suffix = tableSuffix == null || tableSuffix.isBlank() ? defaultTableSuffix(tagType) : tableSuffix;
        return "events.registerTagType(" + name + ".class, " + (shape == null ? "Value" : shape.simpleType().getSimpleName()) + ".class, x -> x."
            + (shape == null ? "value" : shape.member()) + "(), \"" + suffix + "\""
            + (aggregateType == null ? "" : ", tag -> tag.forAggregate(" + aggregateType.getSimpleName() + ".class)") + ");";
    }

    /** JasperFx's {@code ToTableAlias} of the simple name. */
    public static String defaultTableSuffix(Class<?> tagType) {
        return EventTypeNames.toTableAlias(tagType.getSimpleName());
    }

    static String usableSuffix(String tableSuffix) {
        if (tableSuffix != null && tableSuffix.isBlank()) {
            throw new IllegalArgumentException("An empty tag table suffix would name a table every tag type registered that way would share. "
                + "Pass a suffix, or null for the tag type's own name.");
        }
        return tableSuffix;
    }

    @Override
    public String toString() { return tagType.getSimpleName() + " (\"" + tableSuffix + "\")"; }
}
