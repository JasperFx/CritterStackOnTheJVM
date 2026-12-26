package net.jasperfx.events.fetching;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The {@link AggregateWriteCache} a store builds unless it is given one: in the memory of this process, holding at most
 * a fixed number of aggregates, and dropping the one stored longest ago when it is full. JasperFx's class of this name.
 *
 * <p>An entry is touched by being taken, which removes it, and by being stored again, so the order of the last store is
 * the order of use. Every operation holds one lock for a lookup in a hash table.
 */
public final class RecentlyUsedAggregateWriteCache implements AggregateWriteCache {
    /** The number of aggregates kept when none is given. */
    public static final int DEFAULT_SIZE_LIMIT = 1000;

    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<AggregateCacheKey, CachedAggregate> entries = new LinkedHashMap<>();
    private final int sizeLimit;
    private long hits;
    private long misses;

    /** A cache of at most {@value #DEFAULT_SIZE_LIMIT} aggregates. */
    public RecentlyUsedAggregateWriteCache() {
        this(DEFAULT_SIZE_LIMIT);
    }

    /**
     * A cache of at most {@code sizeLimit} aggregates.
     *
     * @throws IllegalArgumentException if {@code sizeLimit} leaves no room for an entry
     */
    public RecentlyUsedAggregateWriteCache(int sizeLimit) {
        if (sizeLimit <= 0) {
            throw new IllegalArgumentException(
                    "The size limit of an aggregate write cache must be at least 1, and it is " + sizeLimit
                            + ": a cache with no room for an entry would miss on every fetch");
        }
        this.sizeLimit = sizeLimit;
    }

    @Override
    public CachedAggregate take(AggregateCacheKey key) {
        lock.lock();
        try {
            CachedAggregate found = entries.remove(key);
            if (found == null) misses++;
            else hits++;
            return found;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void store(AggregateCacheKey key, Object aggregate, long version) {
        CachedAggregate entry = new CachedAggregate(aggregate, version);
        lock.lock();
        try {
            put(key, entry);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean storeIfNewer(AggregateCacheKey key, Object aggregate, long version) {
        CachedAggregate entry = new CachedAggregate(aggregate, version);
        lock.lock();
        try {
            CachedAggregate existing = entries.get(key);
            if (existing != null && existing.version() > version) return false;
            put(key, entry);
            return true;
        } finally {
            lock.unlock();
        }
    }

    // under the lock
    private void put(AggregateCacheKey key, CachedAggregate entry) {
        Objects.requireNonNull(key, "key");
        entries.remove(key); // so that an entry stored again is the newest
        entries.put(key, entry);
        if (entries.size() > sizeLimit) {
            Map.Entry<AggregateCacheKey, CachedAggregate> eldest = entries.firstEntry();
            entries.remove(eldest.getKey());
        }
    }

    @Override
    public void evict(AggregateCacheKey key) {
        lock.lock();
        try {
            entries.remove(key);
        } finally {
            lock.unlock();
        }
    }

    /** The most aggregates this cache keeps. */
    public int sizeLimit() {
        return sizeLimit;
    }

    /** How many aggregates it holds now. */
    public int size() {
        lock.lock();
        try {
            return entries.size();
        } finally {
            lock.unlock();
        }
    }

    /** How many takes found an aggregate, for diagnostics. */
    public long hits() {
        lock.lock();
        try {
            return hits;
        } finally {
            lock.unlock();
        }
    }

    /** How many takes found none, for diagnostics. */
    public long misses() {
        lock.lock();
        try {
            return misses;
        } finally {
            lock.unlock();
        }
    }
}
