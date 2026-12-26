package net.jasperfx.events.grouping;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;

/** The fan-out over a list of events. JasperFx's {@code EventListExtensions}. */
public final class EventLists {
    private EventLists() {
    }

    /** Inserts, behind every event whose data is of the source type, one event per child its data holds. */
    public static <SRC, CHILD> void fanOut(
        List<EventEnvelope<?>> events, Class<SRC> sourceType, Function<? super SRC, ? extends Iterable<? extends CHILD>> fanOut) {
        fanOutEvents(events, sourceType, source -> fanOut.apply(source.data()));
    }

    /** The same, with the function handed the event and not only its data. */
    public static <SRC, CHILD> void fanOutEvents(
        List<EventEnvelope<?>> events, Class<SRC> sourceType,
        Function<? super EventEnvelope<SRC>, ? extends Iterable<? extends CHILD>> fanOut) {
        var matches = new ArrayList<Event<SRC>>();
        for (var event : events) {
            // a child is a copy of its parent, which only the mutable event makes: JasperFx matches Event<T> too
            if (event instanceof Event<?> mutable && sourceType.isInstance(mutable.data())) {
                @SuppressWarnings("unchecked") var typed = (Event<SRC>) mutable;
                matches.add(typed);
            }
        }

        var starting = 0;
        for (var source : matches) {
            var index = indexOf(events, source, starting);
            var children = new ArrayList<EventEnvelope<?>>();
            for (var child : fanOut.apply(source)) children.add(source.withData(child));
            events.addAll(index + 1, children);
            starting = index + children.size();
        }
    }

    // by the object: a child has its parent's id, so Event.equals cannot tell the two apart
    private static int indexOf(List<EventEnvelope<?>> events, Object event, int from) {
        for (int i = Math.max(from, 0); i < events.size(); i++) {
            if (events.get(i) == event) return i;
        }
        return -1;
    }
}
