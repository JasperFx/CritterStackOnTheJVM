package net.jasperfx.events.fetching;

import java.util.Objects;

/**
 * An aggregate taken out of an {@link AggregateWriteCache}: the instance and the version of its stream it reflects.
 *
 * @param aggregate the instance, which only the caller holds now
 * @param version the stream version the instance is at
 */
public record CachedAggregate(Object aggregate, long version) {
    public CachedAggregate {
        Objects.requireNonNull(aggregate, "aggregate");
    }
}
