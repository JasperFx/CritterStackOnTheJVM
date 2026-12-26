package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.List;

/**
 * What a projection or subscription tells the daemon about the events it wants, so that the daemon loads no
 * others. JasperFx's {@code EventFilterable} (and {@code IEventFilterable}).
 */
public class EventFilterable {
    private final List<Class<?>> includedEventTypes = new ArrayList<>();
    private Class<?> streamType;
    private boolean includeArchivedEvents;
    private boolean includeEventTags;

    /**
     * The event types loaded for this projection. Empty means every type: the daemon cannot filter. The list is
     * the projection's own and may be added to.
     */
    public List<Class<?>> includedEventTypes() { return includedEventTypes; }

    /** Adds an event type to the ones loaded for this projection. */
    public void includeType(Class<?> type) {
        includedEventTypes.add(type);
    }

    /** The aggregate type of the streams whose events are loaded, or null for every stream. */
    public Class<?> streamType() { return streamType; }

    /**
     * Limits the events to those of streams started for the aggregate type. Applies to asynchronous projections
     * and subscriptions only.
     */
    public void filterIncomingEventsOnStreamType(Class<?> streamType) {
        this.streamType = streamType;
    }

    /** Whether archived events are loaded too. False by default. */
    public boolean includeArchivedEvents() { return includeArchivedEvents; }

    public void includeArchivedEvents(boolean value) { this.includeArchivedEvents = value; }

    /**
     * Whether the events are loaded with their stored tags, which a projection that groups by a tag needs and
     * the daemon otherwise leaves out.
     */
    public boolean includeEventTags() { return includeEventTags; }

    public void includeEventTags(boolean value) { this.includeEventTags = value; }
}
