package net.jasperfx.projections;

/** A cache that holds nothing. JasperFx's {@code NulloAggregateCache}. */
public final class NulloAggregateCache<K, V> implements AggregateCache<K, V> {
    @Override public V find(K key) { return null; }

    @Override public void store(K key, V item) { }

    @Override public void compactIfNecessary() { }

    @Override public void tryRemove(K key) { }

    @Override public boolean contains(K key) { return false; }
}
