package net.jasperfx.events;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import net.jasperfx.ConcurrencyException;
import net.jasperfx.events.tags.EventTagQuery;
import net.jasperfx.events.tags.TagValueCodec;

/**
 * A save was refused because events matching a boundary's tag query were appended after the boundary was read:
 * JasperFx's {@code DcbConcurrencyException}. Nothing of the save was written; fetch the boundary again and decide again.
 *
 * <p>The store says which of the query's tags moved, and the first event that moved them, when it can. The message
 * says the same, and it names tag values.
 */
public class DcbConcurrencyException extends ConcurrencyException {
    private final transient EventTagQuery query;
    private final long lastSeenSequence;
    private final Long conflictingSequence;
    private final transient List<EventTag> conflictingTags;
    private final String conflictingEventType;

    public DcbConcurrencyException(EventTagQuery query, long lastSeenSequence) {
        this(query, lastSeenSequence, null, null, null);
    }

    /**
     * With where the boundary moved.
     *
     * @param conflictingSequence the lowest sequence past {@code lastSeenSequence} of an event that broke the boundary, or null
     * @param conflictingTags the tags of the query that moved, or null
     * @param conflictingEventType the event type name of the event at {@code conflictingSequence}, or null
     */
    public DcbConcurrencyException(EventTagQuery query, long lastSeenSequence, Long conflictingSequence, List<EventTag> conflictingTags,
                                   String conflictingEventType) {
        super(message(lastSeenSequence, conflictingSequence, conflictingTags, conflictingEventType));
        this.query = Objects.requireNonNull(query, "query");
        this.lastSeenSequence = lastSeenSequence;
        this.conflictingSequence = conflictingSequence;
        this.conflictingTags = conflictingTags == null ? List.of() : List.copyOf(conflictingTags);
        this.conflictingEventType = conflictingEventType;
    }

    /** The boundary's tag query. */
    public EventTagQuery getQuery() { return query; }

    /** The highest sequence the boundary had read. */
    public long getLastSeenSequence() { return lastSeenSequence; }

    /** The sequence of the first event that broke the boundary, or null when the store cannot say. */
    public Long getConflictingSequence() { return conflictingSequence; }

    /** The tags of the query that moved, each once; empty when the store cannot say. */
    public List<EventTag> getConflictingTags() { return conflictingTags; }

    /** The event type name of the event at {@link #getConflictingSequence()}, or null. */
    public String getConflictingEventType() { return conflictingEventType; }

    private static String message(long lastSeen, Long sequence, List<EventTag> tags, String eventType) {
        var hasTags = tags != null && !tags.isEmpty();
        if (sequence == null && !hasTags && eventType == null) {
            return "DCB consistency violation: new events matching the tag query were appended after sequence " + lastSeen;
        }
        var matching = hasTags ? tags.stream().map(DcbConcurrencyException::describe).collect(Collectors.joining(", ")) : "the tag query";
        var details = new ArrayList<String>(2);
        if (eventType != null) details.add(eventType);
        if (sequence != null) details.add("sequence " + sequence);
        return "DCB consistency violation: an event matching " + matching + (details.isEmpty() ? "" : " (" + String.join(", ", details) + ")")
            + " was appended after sequence " + lastSeen;
    }

    /** A bare value as {@code String=C-12}, and a tag type by its own {@code toString()}, which a record's names already. */
    private static String describe(EventTag tag) {
        var name = tag.tagType().getSimpleName();
        // Describing the conflict must never hide it
        try {
            if (TagValueCodec.isSupportedValueType(tag.value().getClass())) return name + "=" + TagValueCodec.format(tag.value());
            var text = tag.value().toString();
            return text == null ? name : text;
        } catch (RuntimeException e) {
            return name;
        }
    }
}
