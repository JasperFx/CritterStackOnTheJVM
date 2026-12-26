package net.jasperfx.projections;

import java.util.Map;
import java.util.Objects;

/** A cache over documents just loaded, which keeps nothing else. JasperFx's {@code DictionaryAggregateCache}. */
public final class DictionaryAggregateCache<K, V> implements AggregateCache<K, V> {
    private final Map<K, V> loaded;

    public DictionaryAggregateCache(Map<K, V> loaded) {
        this.loaded = Objects.requireNonNull(loaded, "loaded");
    }

    @Override public V find(K key) { return loaded.get(key); }

    @Override public void store(K key, V item) { }

    @Override public void compactIfNecessary() { }

    @Override public void tryRemove(K key) { }

    @Override public boolean contains(K key) { return loaded.containsKey(key); }
}
