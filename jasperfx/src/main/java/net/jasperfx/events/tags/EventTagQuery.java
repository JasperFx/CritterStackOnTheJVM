package net.jasperfx.events.tags;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Selects events by their tags, whatever stream they are in: JasperFx's {@code EventTagQuery}. An event is selected
 * when it meets any of the conditions.
 *
 * <pre>{@code
 * EventTagQuery.forTag(course).andEventsOfType(CourseCreated.class, StudentEnrolled.class)
 *     .or(student).andEventsOfType(StudentEnrolled.class);
 * }</pre>
 *
 * <p>A call adds to this query and returns it. A tag is of the type its class says.
 */
public final class EventTagQuery {
    private final List<EventTagQueryCondition> conditions = new ArrayList<>();
    // What andEventsOfType goes on from
    private Object currentTag;

    /** A query with no condition yet. */
    public EventTagQuery() {}

    /** Every event that carries the tag. .NET's {@code EventTagQuery.For}. */
    public static EventTagQuery forTag(Object tag) {
        return new EventTagQuery().or(tag);
    }

    public static EventTagQuery fromConditions(Iterable<EventTagQueryCondition> conditions) {
        var query = new EventTagQuery();
        for (var condition : conditions) query.conditions.add(Objects.requireNonNull(condition, "condition"));
        return query;
    }

    /** Also every event that carries the tag. */
    public EventTagQuery or(Object tag) {
        assertTag(tag);
        conditions.add(new EventTagQueryCondition(null, tag.getClass(), tag));
        currentTag = tag;
        return this;
    }

    /** Also the events of a type that carry the tag. */
    public EventTagQuery or(Class<?> eventType, Object tag) {
        Objects.requireNonNull(eventType, "eventType");
        assertTag(tag);
        conditions.add(new EventTagQueryCondition(eventType, tag.getClass(), tag));
        currentTag = tag;
        return this;
    }

    /**
     * Narrows the last tag named to events of these types, one condition for each.
     *
     * @throws IllegalStateException when no tag was named yet
     */
    public EventTagQuery andEventsOfType(Class<?>... eventTypes) {
        if (currentTag == null) {
            throw new IllegalStateException("andEventsOfType must be called after forTag() or or() to establish the current tag context.");
        }
        if (eventTypes.length == 0) throw new IllegalArgumentException("andEventsOfType needs at least one event type.");
        for (var eventType : eventTypes) Objects.requireNonNull(eventType, "eventType");

        // The condition that takes the tag's events of every type is replaced by these
        for (int i = conditions.size() - 1; i >= 0; i--) {
            var condition = conditions.get(i);
            if (condition.eventType() == null && condition.tagType() == currentTag.getClass() && condition.tagValue().equals(currentTag)) {
                conditions.remove(i);
                break;
            }
        }
        for (var eventType : eventTypes) conditions.add(new EventTagQueryCondition(eventType, currentTag.getClass(), currentTag));
        return this;
    }

    public List<EventTagQueryCondition> conditions() { return Collections.unmodifiableList(conditions); }

    /** The types of the tags the conditions name, each once. */
    public List<Class<?>> tagTypes() {
        var types = new ArrayList<Class<?>>();
        for (var condition : conditions) if (!types.contains(condition.tagType())) types.add(condition.tagType());
        return types;
    }

    /** A query with the same conditions that changes apart from this one. */
    public EventTagQuery copy() { return fromConditions(conditions); }

    private static void assertTag(Object tag) {
        Objects.requireNonNull(tag, "tag");
        if (tag instanceof Class<?> || tag instanceof Iterable<?> || tag.getClass().isArray()) {
            throw new IllegalArgumentException("A " + tag.getClass().getTypeName() + " is not a tag: pass the tags one by one, each with or().");
        }
    }
}
