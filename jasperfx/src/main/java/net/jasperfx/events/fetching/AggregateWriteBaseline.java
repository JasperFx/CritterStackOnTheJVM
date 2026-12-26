package net.jasperfx.events.fetching;

import net.jasperfx.events.EventEnvelope;

import java.util.List;

/**
 * What one stream's fetch for writing got from the {@link AggregateWriteCache}: the aggregate to go on from, if there
 * was one, and where the result is to be written back. JasperFx's {@code AggregateWriteBaseline<T>}, for a store.
 */
public final class AggregateWriteBaseline<T> {
    final AggregateWriteCache cache;
    final AggregateCacheKey key;
    private final T aggregate;
    private final long version;

    AggregateWriteBaseline(AggregateWriteCache cache, AggregateCacheKey key, T aggregate, long version) {
        this.cache = cache;
        this.key = key;
        this.aggregate = aggregate;
        this.version = version;
    }

    /** No cache at all: the baseline of an aggregate type that did not opt in. Registering with it registers nothing. */
    public static <T> AggregateWriteBaseline<T> uncached() {
        return new AggregateWriteBaseline<>(null, null, null, 0L);
    }

    /** The aggregate taken from the cache, or null. Only this caller holds it, so events may be applied to it in place. */
    public T aggregate() {
        return aggregate;
    }

    /** The stream version {@link #aggregate()} is at, or 0 with none. */
    public long version() {
        return version;
    }

    public boolean hasAggregate() {
        return aggregate != null;
    }

    /** The first version to read of the stream: the one after the aggregate's, or 1 with none. */
    public long firstVersionToRead() {
        return version + 1;
    }

    /**
     * True when the stream is past the aggregate and the read found no event past it: they were archived, and the
     * aggregate alone would be stale. The caller goes on {@link #withoutAggregate()} and reads the whole stream.
     */
    public boolean needsArchivalRefetch(List<? extends EventEnvelope<?>> events, long streamVersion) {
        return hasAggregate() && events.isEmpty() && version < streamVersion;
    }

    /** This without its aggregate: a fetch that starts again from nothing still writes back, so the cache is right again after one round. */
    public AggregateWriteBaseline<T> withoutAggregate() {
        return aggregate == null ? this : new AggregateWriteBaseline<>(cache, key, null, 0L);
    }
}
