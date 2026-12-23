package net.jasperfx.internal;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * A read-mostly lookup keyed by {@link Class}: where .NET holds an {@code ImHashMap<Type, T>} in a field and swaps it.
 * Internal to the JasperFx libraries; not an API.
 *
 * <p>The contents are one immutable open-addressing table (keys and values interleaved, a power-of-two capacity at most
 * a quarter full, linear probing, keys compared by identity), held in a volatile field. A read is one volatile load and a
 * probe: no lock, no allocation, no {@code equals} call. A write copies the table and swaps the reference with a
 * compare-and-set, so it costs O(n) and nothing is lost when two writers race.
 *
 * <p>Use it for a registry that belongs to an instance (a store, a database): read on every operation, written when a
 * type is first seen, tens to a few hundred entries. For a process-wide value derived from the class alone, use
 * {@link ClassValue}. For a map written on most operations, or one whose values must be built exactly once (a
 * connection pool), use {@code ConcurrentHashMap}. The measurements and the full rule are in
 * {@code docs/core/INTERNAL_LOOKUPS.md}.
 */
public final class ClassLookup<V> {
    // shared-state: the empty table every lookup starts from; never written (a write copies it)
    private static final Object[] EMPTY = new Object[4];
    private static final VarHandle TABLE;

    static {
        try {
            TABLE = MethodHandles.lookup().findVarHandle(ClassLookup.class, "table", Object[].class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // [key, value, key, value, ...]; never written after it is published
    private volatile Object[] table = EMPTY;

    /** The value for {@code key}, or null. */
    @SuppressWarnings("unchecked")
    public V get(Class<?> key) {
        Object[] t = table;
        int mask = t.length - 2;
        int i = (key.hashCode() << 1) & mask;
        for (;;) {
            Object k = t[i];
            if (k == key) return (V) t[i + 1];
            if (k == null) return null;
            i = (i + 2) & mask;
        }
    }

    public boolean containsKey(Class<?> key) {
        return get(key) != null;
    }

    /** Store {@code value} under {@code key}, replacing what was there. Returns the previous value, or null. */
    @SuppressWarnings("unchecked")
    public V put(Class<?> key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        for (;;) {
            Object[] t = table;
            Object previous = find(t, key);
            if (previous == value) return value;
            if (TABLE.compareAndSet(this, t, with(t, key, value))) return (V) previous;
        }
    }

    /** Store {@code value} unless the key is there. Returns the value already there, or null when this call stored it. */
    @SuppressWarnings("unchecked")
    public V putIfAbsent(Class<?> key, V value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        for (;;) {
            Object[] t = table;
            Object existing = find(t, key);
            if (existing != null) return (V) existing;
            if (TABLE.compareAndSet(this, t, with(t, key, value))) return null;
        }
    }

    /**
     * The value for {@code key}, built by {@code build} when there is none. When threads race, each may build a value;
     * the first one stored wins and every caller gets it. So {@code build} must not do anything that needs undoing.
     * A null from {@code build} stores nothing and is returned.
     */
    public V computeIfAbsent(Class<?> key, Function<? super Class<?>, ? extends V> build) {
        V existing = get(key);
        if (existing != null) return existing;
        V built = build.apply(key);
        if (built == null) return null;
        V winner = putIfAbsent(key, built);
        return winner != null ? winner : built;
    }

    /** Remove the key. Returns the value it had, or null. */
    @SuppressWarnings("unchecked")
    public V remove(Class<?> key) {
        for (;;) {
            Object[] t = table;
            Object existing = find(t, key);
            if (existing == null) return null;
            if (TABLE.compareAndSet(this, t, without(t, key))) return (V) existing;
        }
    }

    public void clear() {
        table = EMPTY;
    }

    public int size() {
        return count(table);
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    /** The keys of one snapshot, in no particular order. */
    public List<Class<?>> keys() {
        Object[] t = table;
        var keys = new ArrayList<Class<?>>();
        for (int i = 0; i < t.length; i += 2) if (t[i] != null) keys.add((Class<?>) t[i]);
        return keys;
    }

    /** The values of one snapshot, in no particular order. */
    @SuppressWarnings("unchecked")
    public List<V> values() {
        Object[] t = table;
        var values = new ArrayList<V>();
        for (int i = 0; i < t.length; i += 2) if (t[i] != null) values.add((V) t[i + 1]);
        return values;
    }

    /** Every entry of one snapshot. */
    @SuppressWarnings("unchecked")
    public void forEach(BiConsumer<? super Class<?>, ? super V> action) {
        Object[] t = table;
        for (int i = 0; i < t.length; i += 2) if (t[i] != null) action.accept((Class<?>) t[i], (V) t[i + 1]);
    }

    // ------------------------------------------------------------------ the immutable table

    private static Object find(Object[] t, Class<?> key) {
        int mask = t.length - 2;
        int i = (key.hashCode() << 1) & mask;
        for (;;) {
            Object k = t[i];
            if (k == key) return t[i + 1];
            if (k == null) return null;
            i = (i + 2) & mask;
        }
    }

    private static int count(Object[] t) {
        int n = 0;
        for (int i = 0; i < t.length; i += 2) if (t[i] != null) n++;
        return n;
    }

    private static void insert(Object[] t, Object key, Object value) {
        int mask = t.length - 2;
        int i = (key.hashCode() << 1) & mask;
        for (;;) {
            Object k = t[i];
            if (k == null) {
                t[i] = key;
                t[i + 1] = value;
                return;
            }
            if (k == key) {
                t[i + 1] = value;
                return;
            }
            i = (i + 2) & mask;
        }
    }

    /** A copy with the entry added or replaced, grown so that it stays at most a quarter full. */
    private static Object[] with(Object[] t, Object key, Object value) {
        int entries = count(t) + 1;
        int length = t.length;
        while (entries * 8 > length) length <<= 1; // length counts two slots per entry: key, value
        Object[] copy;
        if (length == t.length) {
            copy = t.clone();
        } else {
            copy = new Object[length];
            for (int i = 0; i < t.length; i += 2) if (t[i] != null) insert(copy, t[i], t[i + 1]);
        }
        insert(copy, key, value);
        return copy;
    }

    private static Object[] without(Object[] t, Object key) {
        Object[] copy = new Object[t.length];
        for (int i = 0; i < t.length; i += 2) if (t[i] != null && t[i] != key) insert(copy, t[i], t[i + 1]);
        return copy;
    }
}
