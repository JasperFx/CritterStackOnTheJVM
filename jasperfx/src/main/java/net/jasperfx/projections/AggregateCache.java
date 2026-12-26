package net.jasperfx.projections;

/**
 * Projected documents kept between pages, by identity, for one tenant. JasperFx's {@code IAggregateCache}. The
 * daemon owns the caches that outlive a page; the model itself makes {@link DictionaryAggregateCache} and
 * {@link NulloAggregateCache}.
 */
public interface AggregateCache<K, V> {
    /** The cached document, or null. */
    V find(K key);

    void store(K key, V item);

    void compactIfNecessary();

    void tryRemove(K key);

    boolean contains(K key);
}
