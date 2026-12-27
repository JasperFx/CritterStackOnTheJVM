package net.jasperfx.events;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * An event appended through a boundary carries several tags that are stream identities, and no single one of them is
 * primary: JasperFx's {@code AmbiguousTagStreamException}. Nothing was appended.
 */
public class AmbiguousTagStreamException extends IllegalStateException {
    private final transient Class<?> eventType;
    private final transient List<EventTag> candidates;

    public AmbiguousTagStreamException(Class<?> eventType, List<EventTag> candidates) {
        super("Cannot append '" + Objects.requireNonNull(eventType, "eventType").getSimpleName() + "' through a DCB boundary: it carries several "
            + "stream-identity tags (" + candidates.stream().map(tag -> tag.tagType().getSimpleName()).collect(Collectors.joining(", "))
            + "), and no single one of them is marked primary, so there is no one stream it belongs to. Mark the tag type that should name the "
            + "stream with asStreamIdentity(true), or remove asStreamIdentity() from the tag types that are only queried by.");
        this.eventType = eventType;
        this.candidates = List.copyOf(candidates);
    }

    /** The type of the event. */
    public Class<?> getEventType() { return eventType; }

    /** The tags that each name a stream. */
    public List<EventTag> getCandidates() { return candidates; }
}
