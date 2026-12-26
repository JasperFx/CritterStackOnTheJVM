package net.jasperfx.events.tags;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Derives tags from an event's data as it is appended: JasperFx's {@code IEventTagRule}. Registered with
 * {@code tagWith} and {@code tagEventsBy}.
 */
public final class EventTagRule {
    private final Class<?> eventType;
    private final Class<?> tagType;
    private final Function<Object, ? extends Iterable<?>> resolve;

    private EventTagRule(Class<?> eventType, Class<?> tagType, Function<Object, ? extends Iterable<?>> resolve) {
        this.eventType = eventType;
        this.tagType = tagType;
        this.resolve = resolve;
    }

    /** A rule for the events of a type, of the classes that extend it or of those that implement it. */
    public static <E> EventTagRule forEvents(Class<E> eventType, Class<?> tagType, Function<? super E, ?> rule) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(rule, "rule");
        return new EventTagRule(eventType, tagType == Object.class ? null : tagType, data -> {
            if (!eventType.isInstance(data)) return List.of();
            var tag = rule.apply(eventType.cast(data));
            return tag == null ? List.of() : List.of(tag);
        });
    }

    /** One rule for every event of the store. */
    public static EventTagRule storeWide(Function<Object, ? extends Iterable<?>> tagger) {
        Objects.requireNonNull(tagger, "tagger");
        return new EventTagRule(null, null, data -> {
            var tags = tagger.apply(data);
            return tags == null ? List.of() : tags;
        });
    }

    /** What the rule applies to, for a message. */
    public String description() {
        return eventType == null ? "the store-wide rule registered with tagEventsBy()" : eventType.getName();
    }

    /** The type of event the rule was registered for, or null for the store-wide rule. */
    public Class<?> eventType() { return eventType; }

    /** The type of tag the rule was declared to produce, or null when it was not said. */
    public Class<?> tagType() { return tagType; }

    /** The tags of an event, none for one the rule is not for. */
    public List<Object> resolve(Object eventData) {
        var tags = new ArrayList<Object>();
        for (var tag : resolve.apply(eventData)) if (tag != null) tags.add(tag);
        return tags;
    }
}
