package net.jasperfx.events.grouping;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.IdentitySource;
import net.jasperfx.events.StrongTypedIds;
import net.jasperfx.projections.InvalidProjectionException;

/**
 * The declared grouping rules whose identity can be found again from the identity alone. JasperFx's
 * {@code IdentityRules}.
 */
public final class IdentityRules {
    private IdentityRules() {
    }

    /**
     * The rule of {@code identityFromStream(eventType)}: an event whose data is of the type goes to the identity
     * its stream's id or key gives, a strong-typed identifier wrapped.
     */
    public static <ID> BiConsumer<List<EventEnvelope<?>>, EventGrouping<ID>> fromStream(Class<?> eventType, Class<ID> identityType) {
        var identity = IdentitySource.forEvents(identityType);
        return (events, grouping) -> {
            for (var event : events) {
                if (eventType.isInstance(event.data())) grouping.addEvent(identity.apply(event), event);
            }
        };
    }

    /**
     * The rule of {@code identityFromTag(tagType)}: an event goes to the identity of every stored tag of the type
     * it carries, each identity once.
     *
     * @throws InvalidProjectionException when the tag type is neither the identity type nor a wrapper of it
     */
    public static <TAG, ID> BiConsumer<List<EventEnvelope<?>>, EventGrouping<ID>> fromTag(Class<TAG> tagType, Class<ID> identityType) {
        var wrapped = tagType != identityType;
        if (wrapped && (StrongTypedIds.isSimple(tagType) || StrongTypedIds.simpleTypeOf(tagType) != boxed(identityType))) {
            throw new InvalidProjectionException("identityFromTag(" + tagType.getName()
                + ".class) needs the projection's identity to be " + tagType.getName()
                + " or the simple type it wraps, but it is " + identityType.getName());
        }

        return (events, grouping) -> {
            for (var event : events) {
                var tags = event.tags();
                if (tags == null || tags.isEmpty()) continue;

                List<ID> ids = null;
                for (var tag : tags) {
                    if (tag.tagType() != tagType) continue;

                    @SuppressWarnings("unchecked")
                    var id = (ID) (wrapped ? StrongTypedIds.tryUnwrap(tag.value()) : tag.value());
                    if (ids == null) ids = new ArrayList<>(2);
                    if (!ids.contains(id)) ids.add(id);
                }

                if (ids == null) continue;
                for (var id : ids) grouping.addEvent(id, event);
            }
        };
    }

    private static Class<?> boxed(Class<?> type) {
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        return type;
    }
}
