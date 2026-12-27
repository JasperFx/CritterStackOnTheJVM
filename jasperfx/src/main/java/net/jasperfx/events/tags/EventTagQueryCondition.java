package net.jasperfx.events.tags;

import java.util.Objects;

/**
 * One condition of an {@link EventTagQuery}: the events that carry a tag, or those of one type that do. JasperFx's
 * {@code EventTagQueryCondition}.
 *
 * @param eventType the event type, or null for every type
 * @param tagType the registered type of the tag
 * @param tagValue the tag itself, an instance of {@code tagType}
 */
public record EventTagQueryCondition(Class<?> eventType, Class<?> tagType, Object tagValue) {
    public EventTagQueryCondition {
        Objects.requireNonNull(tagType, "tagType");
        Objects.requireNonNull(tagValue, "tagValue");
    }
}
