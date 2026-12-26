package net.jasperfx.events.tags;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import net.jasperfx.events.AmbiguousTagStreamException;
import net.jasperfx.events.EventTag;
import net.jasperfx.events.StreamIdentity;

/**
 * Which stream an event appended through a boundary goes to, from its tags: JasperFx's {@code TagStreamRouting}.
 *
 * <ol>
 * <li>The tags whose type is a stream identity ({@link TagTypeRegistration#asStreamIdentity(boolean)}) decide alone when
 * there are any. One distinct value names the stream. Of several, the single primary one does; without one the event is
 * refused.</li>
 * <li>Else the first tag whose type names an aggregate ({@link TagTypeRegistration#forAggregate}) and whose value can name
 * a stream of this store: any value where streams are named by a string, only a {@code UUID} where they are not.</li>
 * <li>Else none.</li>
 * </ol>
 */
public final class TagStreamRouting {
    private TagStreamRouting() {}

    /**
     * The stream an event belongs to.
     *
     * @param registration the tag type whose value names the stream
     * @param streamId a {@code UUID}, or the tag value's text in a store whose streams are named by a string
     * @param byStreamIdentity whether a stream identity tag named it, and not a tag's aggregate
     */
    public record TagStream(TagTypeRegistration registration, Object streamId, boolean byStreamIdentity) {}

    /**
     * The stream of an event with these tags, or null when no tag names one.
     *
     * @param eventType the event's type, for a refusal's message
     * @param findTagType a tag type's registration, or null
     * @throws AmbiguousTagStreamException for several stream identities and no single primary one
     * @throws IllegalStateException for a stream identity tag whose value cannot name a stream of this store
     */
    public static TagStream findStream(Class<?> eventType, List<EventTag> tags, Function<Class<?>, TagTypeRegistration> findTagType,
                                       StreamIdentity streamIdentity) {
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(tags, "tags");
        Objects.requireNonNull(findTagType, "findTagType");
        var found = byStreamIdentity(eventType, tags, findTagType, streamIdentity);
        return found != null ? found : byAggregate(tags, findTagType, streamIdentity);
    }

    private static TagStream byStreamIdentity(Class<?> eventType, List<EventTag> tags, Function<Class<?>, TagTypeRegistration> findTagType,
                                              StreamIdentity streamIdentity) {
        var streams = new ArrayList<TagStream>(1);
        var candidates = new ArrayList<EventTag>(1);
        for (var tag : tags) {
            var registration = findTagType.apply(tag.tagType());
            if (registration == null || !registration.isStreamIdentity()) continue;
            var streamId = streamIdFor(registration.extractValue(tag.value()), streamIdentity);
            if (streamId == null) {
                throw new IllegalStateException("Cannot append '" + eventType.getSimpleName() + "' through a DCB boundary: its tag "
                    + registration.tagType().getSimpleName() + " is declared a stream identity, but it wraps a "
                    + registration.simpleType().getSimpleName() + " and this store's streams are keyed by UUID. Only a UUID tag can be a stream "
                    + "identity on a store with UUID stream identity.");
            }
            // The same value tagged twice is one stream
            var known = streams.stream().anyMatch(x -> x.registration().tagType() == registration.tagType() && x.streamId().equals(streamId));
            if (known) continue;
            streams.add(new TagStream(registration, streamId, true));
            candidates.add(tag);
        }
        if (streams.isEmpty()) return null;
        if (streams.size() == 1) return streams.get(0);
        var primaries = streams.stream().filter(x -> x.registration().isPrimaryStreamIdentity()).toList();
        if (primaries.size() == 1) return primaries.get(0);
        throw new AmbiguousTagStreamException(eventType, candidates);
    }

    private static TagStream byAggregate(List<EventTag> tags, Function<Class<?>, TagTypeRegistration> findTagType, StreamIdentity streamIdentity) {
        for (var tag : tags) {
            var registration = findTagType.apply(tag.tagType());
            if (registration == null || registration.aggregateType() == null) continue;
            var streamId = streamIdFor(registration.extractValue(tag.value()), streamIdentity);
            if (streamId != null) return new TagStream(registration, streamId, false);
        }
        return null;
    }

    private static Object streamIdFor(Object value, StreamIdentity streamIdentity) {
        if (streamIdentity == StreamIdentity.AS_STRING) return TagValueCodec.format(value);
        return value instanceof UUID ? value : null;
    }
}
