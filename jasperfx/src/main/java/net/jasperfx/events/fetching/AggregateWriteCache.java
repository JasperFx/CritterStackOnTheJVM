package net.jasperfx.events.fetching;

/**
 * Aggregates kept between sessions as the starting point of the next {@code fetchForWriting} of their stream:
 * JasperFx's {@code IAggregateWriteCache}. A store asks it only for the aggregate types that opted in.
 *
 * <p><b>A cached aggregate is a starting point and nothing more.</b> A fetch still reads the stream's version, and the
 * events after the cached version, from the database every time, and the save still checks the version. So an entry
 * that is behind costs a longer read, one that cannot be used is dropped, and no entry hides a concurrent write. That
 * is why a cache in the memory of one process is enough, and why dropping an entry at any time is right.
 *
 * <p>An implementation is called from many threads at once.
 */
public interface AggregateWriteCache {
    /**
     * Take the aggregate for {@code key} out of the cache, or null when there is none. <b>Finding it and removing it
     * are one step:</b> an aggregate is usually mutable and the caller applies events to the instance, so exactly one
     * caller may ever be handed it. Everybody else gets null and reads the stream from the database.
     */
    CachedAggregate take(AggregateCacheKey key);

    /**
     * Keep {@code aggregate}, which is at {@code version} of its stream. The version has to be the one the instance
     * reflects: an entry that claims events it does not hold would be used as if it held them.
     */
    void store(AggregateCacheKey key, Object aggregate, long version);

    /**
     * {@link #store}, unless the cache holds a later version for the key: a session that read version 5 may finish
     * after one that wrote version 7. At equal versions the new instance is kept.
     *
     * <p>This default takes the entry and stores one of the two, so an implementation that counts its takes, or that
     * can do it in one step, overrides it.
     *
     * @return whether {@code aggregate} was stored
     */
    default boolean storeIfNewer(AggregateCacheKey key, Object aggregate, long version) {
        CachedAggregate existing = take(key);
        if (existing != null && existing.version() > version) {
            store(key, existing.aggregate(), existing.version());
            return false;
        }
        store(key, aggregate, version);
        return true;
    }

    /** Drop the entry for {@code key}, if there is one. Always safe: the next fetch reads the database. */
    void evict(AggregateCacheKey key);
}
