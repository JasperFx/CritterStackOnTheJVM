package net.jasperfx.events;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import net.jasperfx.events.tags.EventTagQuery;

/**
 * A query over the events of every stream, by a criteria object: JasperFx's {@code EventQuery}. Every filter is
 * optional and the filters given are combined with AND; the result is ordered by sequence ascending and paged
 * ({@link PagedEvents}).
 *
 * <pre>{@code
 * EventQuery query = EventQuery.builder().streamId(id.toString()).eventTypeName("trip_leg").pageSize(20).build();
 * }</pre>
 *
 * <p>A window is inclusive at both ends, and an inverted one (a floor above its ceiling, a from after its to) is a
 * well-formed range that holds nothing: an empty page, never an error.
 *
 * <p><b>A supplied filter is honored or refused, never ignored.</b> A store that cannot honor one calls
 * {@link #assertFiltersAreSupported(Set)} and the query fails by the filter's name, because results that ignored it
 * would read as filtered (jasperfx#737).
 *
 * <p>Tags are filtered by in one of two ways, never both: {@link #tagConditions()}, tags the caller holds as values,
 * any of which selects an event; or {@link #tagValues()}, names and texts, all of which an event has to match.
 * {@link #includeTags()} is no filter: it asks for the tags of the events on the page.
 */
public final class EventQuery {
    /** JasperFx's default page size. */
    public static final int DEFAULT_PAGE_SIZE = 50;

    private static final EventQuery ALL = new Builder().build();

    private final String eventTypeName;
    private final List<String> eventTypeNames;
    private final String streamId;
    private final int pageNumber;
    private final int pageSize;
    private final String correlationId;
    private final String causationId;
    private final String userName;
    private final String tenantId;
    private final Instant timestampFrom;
    private final Instant timestampTo;
    private final Long sequenceFloor;
    private final Long sequenceCeiling;
    private final EventTagQuery tagConditions;
    private final Map<String, String> tagValues;
    private final boolean includeTags;

    private EventQuery(Builder b) {
        this.eventTypeName = b.eventTypeName;
        this.eventTypeNames = List.copyOf(b.eventTypeNames);
        this.streamId = b.streamId;
        this.pageNumber = b.pageNumber;
        this.pageSize = b.pageSize;
        this.correlationId = b.correlationId;
        this.causationId = b.causationId;
        this.userName = b.userName;
        this.tenantId = b.tenantId;
        this.timestampFrom = b.timestampFrom;
        this.timestampTo = b.timestampTo;
        this.sequenceFloor = b.sequenceFloor;
        this.sequenceCeiling = b.sequenceCeiling;
        this.tagConditions = b.tagConditions == null ? null : b.tagConditions.copy();
        this.tagValues = Collections.unmodifiableMap(new LinkedHashMap<>(b.tagValues));
        this.includeTags = b.includeTags;
    }

    /** A query with no filter: every event, the first page of {@value #DEFAULT_PAGE_SIZE}. */
    public static EventQuery all() {
        return ALL;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** A builder holding this query's settings. */
    public Builder toBuilder() {
        Builder b = new Builder();
        b.eventTypeName = eventTypeName;
        b.eventTypeNames.addAll(eventTypeNames);
        b.streamId = streamId;
        b.pageNumber = pageNumber;
        b.pageSize = pageSize;
        b.correlationId = correlationId;
        b.causationId = causationId;
        b.userName = userName;
        b.tenantId = tenantId;
        b.timestampFrom = timestampFrom;
        b.timestampTo = timestampTo;
        b.sequenceFloor = sequenceFloor;
        b.sequenceCeiling = sequenceCeiling;
        b.tagConditions = tagConditions;
        b.tagValues.putAll(tagValues);
        b.includeTags = includeTags;
        return b;
    }

    /**
     * One event type name to match exactly (the alias the store keeps in its {@code type} column), or null for no
     * filter. With {@link #eventTypeNames()} too, the filter is the union of both: {@link #combinedEventTypeNames()}.
     */
    public String eventTypeName() {
        return eventTypeName;
    }

    /** Event type names of which an event is to carry one; empty for no filter. */
    public List<String> eventTypeNames() {
        return eventTypeNames;
    }

    /** The stream to read the events of, as text: a {@code UUID}'s text or a stream key. Null for no filter. */
    public String streamId() {
        return streamId;
    }

    /** The page asked for, counted from 1; 1 by default. A page below 1 is page 1. */
    public int pageNumber() {
        return pageNumber;
    }

    /** The number of events in a page; {@value #DEFAULT_PAGE_SIZE} by default. */
    public int pageSize() {
        return pageSize;
    }

    public String correlationId() {
        return correlationId;
    }

    public String causationId() {
        return causationId;
    }

    public String userName() {
        return userName;
    }

    /** The tenant to read the events of, or null for the reader's own. */
    public String tenantId() {
        return tenantId;
    }

    /** Events stamped at this time or later, or null for no lower bound. */
    public Instant timestampFrom() {
        return timestampFrom;
    }

    /** Events stamped at this time or earlier, or null for no upper bound. */
    public Instant timestampTo() {
        return timestampTo;
    }

    /** Events at this sequence or above, or null for no lower bound. */
    public Long sequenceFloor() {
        return sequenceFloor;
    }

    /** Events at this sequence or below, or null for no upper bound. */
    public Long sequenceCeiling() {
        return sequenceCeiling;
    }

    /**
     * The tags an event is selected by, or null for no filter: an event that meets any of the conditions. The value
     * of a tag is compared as the value it is. A copy: changing it does not change this query.
     */
    public EventTagQuery tagConditions() {
        return tagConditions == null ? null : tagConditions.copy();
    }

    /**
     * Tag names and the text of the value an event has to carry for each; empty for no filter. For a caller that has
     * text and not the tag types.
     *
     * <p>A name is a tag type's simple name or its table suffix, in any case; a name no tag type of the store has is
     * refused with an {@code IllegalArgumentException}, because an empty page would read as "no such event". A value is
     * compared with the text of the stored one, whatever the case of either.
     */
    public Map<String, String> tagValues() {
        return tagValues;
    }

    /**
     * Whether every event of the page is to carry all of its tags ({@link EventEnvelope#tags()}), and an empty list when
     * it has none. When false, the tags of the events are not read, and {@code tags()} is null.
     */
    public boolean includeTags() {
        return includeTags;
    }

    /**
     * The event type names of the filter as one list: {@link #eventTypeName()} first, then
     * {@link #eventTypeNames()}, each name once. Empty when neither is given. JasperFx's
     * {@code CombinedEventTypeNames}.
     */
    public List<String> combinedEventTypeNames() {
        if (eventTypeName == null && eventTypeNames.isEmpty()) return List.of();

        List<String> names = new ArrayList<>(eventTypeNames.size() + 1);
        if (eventTypeName != null) names.add(eventTypeName);
        for (String name : eventTypeNames) {
            if (!names.contains(name)) names.add(name);
        }
        return Collections.unmodifiableList(names);
    }

    /** The filters this query supplies; paging is none. JasperFx's {@code SpecifiedFilters}. */
    public Set<EventQueryFilter> specifiedFilters() {
        EnumSet<EventQueryFilter> filters = EnumSet.noneOf(EventQueryFilter.class);
        if (eventTypeName != null) filters.add(EventQueryFilter.EVENT_TYPE_NAME);
        if (!eventTypeNames.isEmpty()) filters.add(EventQueryFilter.EVENT_TYPE_NAMES);
        if (streamId != null) filters.add(EventQueryFilter.STREAM_ID);
        if (correlationId != null) filters.add(EventQueryFilter.CORRELATION_ID);
        if (causationId != null) filters.add(EventQueryFilter.CAUSATION_ID);
        if (userName != null) filters.add(EventQueryFilter.USER_NAME);
        if (tenantId != null) filters.add(EventQueryFilter.TENANT_ID);
        if (timestampFrom != null) filters.add(EventQueryFilter.TIMESTAMP_FROM);
        if (timestampTo != null) filters.add(EventQueryFilter.TIMESTAMP_TO);
        if (sequenceFloor != null) filters.add(EventQueryFilter.SEQUENCE_FLOOR);
        if (sequenceCeiling != null) filters.add(EventQueryFilter.SEQUENCE_CEILING);
        if (tagConditions != null) filters.add(EventQueryFilter.TAG_CONDITIONS);
        if (!tagValues.isEmpty()) filters.add(EventQueryFilter.TAG_VALUES);
        return Collections.unmodifiableSet(filters);
    }

    /**
     * Fail when this query names its tags both ways: JasperFx's {@code AssertIsWellFormed}.
     *
     * @throws IllegalArgumentException when both {@link #tagConditions()} and {@link #tagValues()} are supplied
     */
    public void assertIsWellFormed() {
        if (tagConditions != null && !tagValues.isEmpty()) {
            throw new IllegalArgumentException("EventQuery.tagConditions and EventQuery.tagValues are alternative spellings of the tag "
                + "filter, conditions of which an event meets any and names and values of which it matches all, and cannot be "
                + "combined. Supply one or the other.");
        }
    }

    /**
     * Fail when this query supplies a filter that is not among {@code supportedFilters}: JasperFx's
     * {@code AssertFiltersAreSupported}. The message names each such filter. {@link #assertIsWellFormed()} comes first.
     *
     * @throws IllegalArgumentException when the query is not well formed
     * @throws UnsupportedOperationException naming the filters the store does not honor
     */
    public void assertFiltersAreSupported(Set<EventQueryFilter> supportedFilters) {
        Objects.requireNonNull(supportedFilters, "supportedFilters");
        assertIsWellFormed();
        StringJoiner names = new StringJoiner(", ");
        boolean unsupported = false;
        for (EventQueryFilter filter : specifiedFilters()) {
            if (!supportedFilters.contains(filter)) {
                unsupported = true;
                names.add("EventQuery." + filter.member());
            }
        }
        if (!unsupported) return;

        throw new UnsupportedOperationException(
            "This event store does not support the supplied event query filter(s) " + names + ". "
                + "A supplied filter must be honored or refused, never silently ignored: unfiltered results would read as filtered.");
    }

    /** Builds an {@link EventQuery}. A member that is not set is no filter. */
    public static final class Builder {
        private String eventTypeName;
        private final List<String> eventTypeNames = new ArrayList<>();
        private String streamId;
        private int pageNumber = 1;
        private int pageSize = DEFAULT_PAGE_SIZE;
        private String correlationId;
        private String causationId;
        private String userName;
        private String tenantId;
        private Instant timestampFrom;
        private Instant timestampTo;
        private Long sequenceFloor;
        private Long sequenceCeiling;
        private EventTagQuery tagConditions;
        private final Map<String, String> tagValues = new LinkedHashMap<>();
        private boolean includeTags;

        private Builder() {
        }

        public Builder eventTypeName(String eventTypeName) {
            this.eventTypeName = eventTypeName;
            return this;
        }

        /** Replaces the list of names. */
        public Builder eventTypeNames(Collection<String> eventTypeNames) {
            this.eventTypeNames.clear();
            for (String name : eventTypeNames) this.eventTypeNames.add(Objects.requireNonNull(name, "an event type name"));
            return this;
        }

        /** Replaces the list of names. */
        public Builder eventTypeNames(String... eventTypeNames) {
            return eventTypeNames(List.of(eventTypeNames));
        }

        public Builder streamId(String streamId) {
            this.streamId = streamId;
            return this;
        }

        public Builder pageNumber(int pageNumber) {
            this.pageNumber = pageNumber;
            return this;
        }

        public Builder pageSize(int pageSize) {
            this.pageSize = pageSize;
            return this;
        }

        public Builder correlationId(String correlationId) {
            this.correlationId = correlationId;
            return this;
        }

        public Builder causationId(String causationId) {
            this.causationId = causationId;
            return this;
        }

        public Builder userName(String userName) {
            this.userName = userName;
            return this;
        }

        public Builder tenantId(String tenantId) {
            this.tenantId = tenantId;
            return this;
        }

        public Builder timestampFrom(Instant timestampFrom) {
            this.timestampFrom = timestampFrom;
            return this;
        }

        public Builder timestampTo(Instant timestampTo) {
            this.timestampTo = timestampTo;
            return this;
        }

        public Builder sequenceFloor(Long sequenceFloor) {
            this.sequenceFloor = sequenceFloor;
            return this;
        }

        public Builder sequenceCeiling(Long sequenceCeiling) {
            this.sequenceCeiling = sequenceCeiling;
            return this;
        }

        /** Only events that meet a condition of {@code tagConditions}; null for no filter. Not with {@link #tagValue}. */
        public Builder tagConditions(EventTagQuery tagConditions) {
            this.tagConditions = tagConditions;
            return this;
        }

        /** Only events that carry a tag called {@code tagName} whose value reads {@code value}. Not with {@link #tagConditions}. */
        public Builder tagValue(String tagName, String value) {
            tagValues.put(Objects.requireNonNull(tagName, "tagName"), Objects.requireNonNull(value, "value"));
            return this;
        }

        /** Replaces the names and values. */
        public Builder tagValues(Map<String, String> tagValues) {
            this.tagValues.clear();
            tagValues.forEach(this::tagValue);
            return this;
        }

        /** Read the tags of the events on the page too. */
        public Builder includeTags(boolean includeTags) {
            this.includeTags = includeTags;
            return this;
        }

        public EventQuery build() {
            return new EventQuery(this);
        }
    }
}
