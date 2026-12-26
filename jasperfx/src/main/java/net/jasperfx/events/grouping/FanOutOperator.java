package net.jasperfx.events.grouping;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import net.jasperfx.events.EventEnvelope;

/**
 * A fan-out rule over the events whose data is of one type. JasperFx's {@code FanOutOperator<TSource>} with its
 * two forms, {@code FanOutEventDataOperator} ({@link #ofData}) and {@code FanOutEventOperator}
 * ({@link #ofEvent}).
 */
public abstract class FanOutOperator<SRC> implements FanOutRule {
    private final Class<SRC> originatingType;
    private FanoutMode mode = FanoutMode.AFTER_GROUPING;

    protected FanOutOperator(Class<SRC> originatingType) {
        this.originatingType = Objects.requireNonNull(originatingType, "originatingType");
    }

    @Override
    public Class<SRC> originatingType() { return originatingType; }

    @Override
    public FanoutMode mode() { return mode; }

    public FanOutOperator<SRC> mode(FanoutMode mode) {
        this.mode = Objects.requireNonNull(mode, "mode");
        return this;
    }

    /** Fans out by the event's data. */
    public static <SRC, CHILD> FanOutOperator<SRC> ofData(
        Class<SRC> sourceType, Function<? super SRC, ? extends Iterable<? extends CHILD>> fanOut) {
        Objects.requireNonNull(fanOut, "fanOut");
        return new FanOutOperator<>(sourceType) {
            @Override
            public List<EventEnvelope<?>> apply(List<EventEnvelope<?>> events) {
                var raw = mutable(events);
                EventLists.fanOut(raw, sourceType, fanOut);
                return raw;
            }
        };
    }

    /** Fans out by the event, for children that depend on its metadata. */
    public static <SRC, CHILD> FanOutOperator<SRC> ofEvent(
        Class<SRC> sourceType, Function<? super EventEnvelope<SRC>, ? extends Iterable<? extends CHILD>> fanOut) {
        Objects.requireNonNull(fanOut, "fanOut");
        return new FanOutOperator<>(sourceType) {
            @Override
            public List<EventEnvelope<?>> apply(List<EventEnvelope<?>> events) {
                var raw = mutable(events);
                EventLists.fanOutEvents(raw, sourceType, fanOut);
                return raw;
            }
        };
    }

    private static List<EventEnvelope<?>> mutable(List<EventEnvelope<?>> events) {
        return events instanceof ArrayList<EventEnvelope<?>> ? events : new ArrayList<>(events);
    }
}
