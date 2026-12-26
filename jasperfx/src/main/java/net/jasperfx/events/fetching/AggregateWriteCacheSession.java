package net.jasperfx.events.fetching;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One session's dealings with the {@link AggregateWriteCache}, for a store: take a baseline when a stream is fetched for
 * writing, {@linkplain #register register} the aggregate handed to the caller, and write it back after the commit.
 * JasperFx's class of this name, whose rules keep a cache from ever serving a wrong aggregate:
 *
 * <ul>
 *   <li><b>Nothing reaches the cache before {@link #flush()}.</b> The aggregate is its caller's until the commit.
 *   <li><b>An entry carries the version its instance reflects,</b> never the version the commit reached: the one it was
 *       fetched at, unless {@link #advance} hands over the instance the commit really produced.
 *   <li><b>{@link #flush()} only after a commit that has happened,</b> and {@link #discard()} for anything else.
 * </ul>
 *
 * <p>Like the session it belongs to, it is not thread-safe; the cache behind it is.
 */
public class AggregateWriteCacheSession {
    // by key, so a second fetch of a stream in one session replaces the first and two tenants' equal ids stay apart
    private LinkedHashMap<AggregateCacheKey, PendingWrite> pending;

    private record PendingWrite(AggregateWriteCache cache, Object aggregate, long version) {}

    /** Whether an aggregate waits to be written back. */
    public boolean hasPendingWrites() {
        return pending != null && !pending.isEmpty();
    }

    /**
     * Take the cached aggregate of a stream whose version the caller knows. One that is ahead of the stream, which a
     * restored database leaves behind, is refused, and is gone from the cache. A stream that is not stored is at 0.
     */
    public <T> AggregateWriteBaseline<T> takeBaseline(Class<T> type, AggregateWriteCache cache, AggregateCacheKey key, long streamVersion) {
        AggregateWriteBaseline<T> baseline = takeBaseline(type, cache, key);
        return baseline.version() > streamVersion ? baseline.withoutAggregate() : baseline;
    }

    /**
     * Take the cached aggregate of a stream whose version is still to be read, for a caller that has to know what to
     * ask the database for. The caller compares {@link AggregateWriteBaseline#version()} with the stream's.
     */
    public <T> AggregateWriteBaseline<T> takeBaseline(Class<T> type, AggregateWriteCache cache, AggregateCacheKey key) {
        Objects.requireNonNull(cache, "cache");
        CachedAggregate taken = cache.take(key);
        // an entry at no version describes no event, and the whole stream would be applied to it; one of another type is a miss
        if (taken != null && taken.version() > 0 && type.isInstance(taken.aggregate())) {
            return new AggregateWriteBaseline<>(cache, key, type.cast(taken.aggregate()), taken.version());
        }
        return new AggregateWriteBaseline<>(cache, key, null, 0L);
    }

    /**
     * Owe the cache {@code aggregate}, the instance handed to the caller, at the {@code version} it was fetched at. No
     * aggregate, a stream that is not stored (version 0) and an {@linkplain AggregateWriteBaseline#uncached() uncached}
     * baseline register nothing.
     */
    public <T> void register(AggregateWriteBaseline<T> baseline, T aggregate, long version) {
        if (aggregate == null || version <= 0 || baseline.cache == null) return;
        if (pending == null) pending = new LinkedHashMap<>();
        pending.put(baseline.key, new PendingWrite(baseline.cache, aggregate, version));
    }

    /**
     * The commit produced newer state for a registered stream, as a store's inline projection does: write back this
     * instance at this version instead. False when nothing is registered for the key, or a later version is.
     */
    public boolean advance(AggregateCacheKey key, Object aggregate, long version) {
        Objects.requireNonNull(aggregate, "aggregate");
        PendingWrite existing = pending == null ? null : pending.get(key);
        if (existing == null || existing.version() > version) return false;
        pending.put(key, new PendingWrite(existing.cache(), aggregate, version));
        return true;
    }

    /** Owe the cache nothing for this one stream: its instance no longer matches the version it was registered at. */
    public void discard(AggregateCacheKey key) {
        if (pending != null) pending.remove(key);
    }

    /** Owe the cache nothing: the commit failed, or may never happen. */
    public void discard() {
        pending = null;
    }

    /**
     * Write back everything registered, once, with {@link AggregateWriteCache#storeIfNewer}. Only after the commit has
     * happened, so nothing a cache throws comes out of here: it would report a committed save as failed.
     */
    public void flush() {
        LinkedHashMap<AggregateCacheKey, PendingWrite> writes = pending;
        if (writes == null) return;
        pending = null;
        for (Map.Entry<AggregateCacheKey, PendingWrite> entry : writes.entrySet()) {
            PendingWrite write = entry.getValue();
            try {
                write.cache().storeIfNewer(entry.getKey(), write.aggregate(), write.version());
            } catch (RuntimeException ignored) {
                // an entry that was not stored costs one read of the stream
            }
            try {
                onPublished(entry.getKey(), write.aggregate());
            } catch (RuntimeException ignored) {
                // as above: the commit has happened
            }
        }
    }

    /**
     * This session is done with {@code aggregate}, whether or not the cache kept it. For a store that has to let go of
     * the instance too, because another session may be handed it from now on.
     */
    protected void onPublished(AggregateCacheKey key, Object aggregate) {}
}
