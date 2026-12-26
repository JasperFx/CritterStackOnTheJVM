package net.jasperfx.events;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * The filter members of an {@link EventQuery}, used by a store to say which of them it honors: JasperFx's
 * {@code EventQueryFilters}, a flags enum there and a set of these here. Paging is not a filter.
 *
 * <p>The sets below are built at each call and kept by whoever asks (a store keeps the one it honors): the class
 * holds no collection of its own.
 */
public enum EventQueryFilter {
    EVENT_TYPE_NAME("eventTypeName"),
    STREAM_ID("streamId"),
    CORRELATION_ID("correlationId"),
    CAUSATION_ID("causationId"),
    USER_NAME("userName"),
    TENANT_ID("tenantId"),
    EVENT_TYPE_NAMES("eventTypeNames"),
    TIMESTAMP_FROM("timestampFrom"),
    TIMESTAMP_TO("timestampTo"),
    SEQUENCE_FLOOR("sequenceFloor"),
    SEQUENCE_CEILING("sequenceCeiling"),
    TAG_CONDITIONS("tagConditions"),
    TAG_VALUES("tagValues");

    private final String member;

    EventQueryFilter(String member) {
        this.member = member;
    }

    /** The member of {@link EventQuery} this filter is, as its builder names it. */
    public String member() {
        return member;
    }

    /** The six filters every store has had: JasperFx's {@code Baseline}. */
    public static Set<EventQueryFilter> baseline() {
        return Collections.unmodifiableSet(EnumSet.of(EVENT_TYPE_NAME, STREAM_ID, CORRELATION_ID, CAUSATION_ID, USER_NAME, TENANT_ID));
    }

    /** {@link #TIMESTAMP_FROM} and {@link #TIMESTAMP_TO}. */
    public static Set<EventQueryFilter> timestampWindow() {
        return Collections.unmodifiableSet(EnumSet.of(TIMESTAMP_FROM, TIMESTAMP_TO));
    }

    /** {@link #SEQUENCE_FLOOR} and {@link #SEQUENCE_CEILING}. */
    public static Set<EventQueryFilter> sequenceWindow() {
        return Collections.unmodifiableSet(EnumSet.of(SEQUENCE_FLOOR, SEQUENCE_CEILING));
    }

    /** Both spellings of the tag filter, of which a query supplies one: {@link #TAG_CONDITIONS} and {@link #TAG_VALUES}. */
    public static Set<EventQueryFilter> tags() {
        return Collections.unmodifiableSet(EnumSet.of(TAG_CONDITIONS, TAG_VALUES));
    }

    /** Every filter: what a store that honors them all declares. */
    public static Set<EventQueryFilter> all() {
        return Collections.unmodifiableSet(EnumSet.allOf(EventQueryFilter.class));
    }
}
