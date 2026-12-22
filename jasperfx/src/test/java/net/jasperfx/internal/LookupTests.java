package net.jasperfx.internal;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The internal read-mostly lookups of issue #27: {@link ClassLookup} and {@link KeyLookup}. */
class LookupTests {
    private static final List<Class<?>> CLASSES = List.of(
            String.class, Integer.class, Long.class, Double.class, Float.class, Short.class, Byte.class, Character.class,
            Boolean.class, Object.class, Number.class, Math.class, Thread.class, Runnable.class, Iterable.class,
            java.util.List.class, java.util.Map.class, java.util.Set.class, java.util.UUID.class, java.util.Optional.class,
            java.util.ArrayList.class, java.util.HashMap.class, java.util.HashSet.class, java.util.TreeMap.class,
            java.time.Instant.class, java.time.Duration.class, java.time.LocalDate.class, java.time.Clock.class,
            java.math.BigDecimal.class, java.math.BigInteger.class, int.class, long.class, int[].class, String[].class);

    // ------------------------------------------------------------------ ClassLookup

    @Test
    void class_lookup_finds_every_entry_as_it_grows() {
        var lookup = new ClassLookup<String>();
        assertTrue(lookup.isEmpty());
        assertNull(lookup.get(String.class));

        for (int i = 0; i < CLASSES.size(); i++) {
            assertNull(lookup.put(CLASSES.get(i), CLASSES.get(i).getName()));
            assertEquals(i + 1, lookup.size());
            for (int j = 0; j <= i; j++) assertEquals(CLASSES.get(j).getName(), lookup.get(CLASSES.get(j)));
            for (int j = i + 1; j < CLASSES.size(); j++) assertNull(lookup.get(CLASSES.get(j)));
        }

        assertEquals(new HashSet<>(CLASSES), new HashSet<>(lookup.keys()));
        assertEquals(CLASSES.size(), lookup.values().size());
    }

    @Test
    void class_lookup_put_replaces_and_put_if_absent_keeps_the_first() {
        var lookup = new ClassLookup<String>();
        assertNull(lookup.putIfAbsent(String.class, "first"));
        assertEquals("first", lookup.putIfAbsent(String.class, "second"));
        assertEquals("first", lookup.get(String.class));

        assertEquals("first", lookup.put(String.class, "third"));
        assertEquals("third", lookup.get(String.class));
        assertEquals(1, lookup.size());
    }

    @Test
    void class_lookup_compute_if_absent_builds_once_per_key_and_stores_no_null() {
        var lookup = new ClassLookup<String>();
        var builds = new AtomicInteger();

        assertEquals("java.lang.String", lookup.computeIfAbsent(String.class, c -> { builds.incrementAndGet(); return c.getName(); }));
        assertEquals("java.lang.String", lookup.computeIfAbsent(String.class, c -> { builds.incrementAndGet(); return "other"; }));
        assertEquals(1, builds.get());

        assertNull(lookup.computeIfAbsent(Integer.class, c -> null));
        assertFalse(lookup.containsKey(Integer.class));
        assertThrows(IllegalStateException.class, () -> lookup.computeIfAbsent(Long.class, c -> { throw new IllegalStateException("no"); }));
        assertFalse(lookup.containsKey(Long.class));
    }

    @Test
    void class_lookup_removes_and_clears() {
        var lookup = new ClassLookup<String>();
        for (var c : CLASSES) lookup.put(c, c.getName());

        for (int i = 0; i < CLASSES.size(); i += 2) assertEquals(CLASSES.get(i).getName(), lookup.remove(CLASSES.get(i)));
        assertNull(lookup.remove(CLASSES.get(0)));
        for (int i = 0; i < CLASSES.size(); i++) {
            if (i % 2 == 0) assertNull(lookup.get(CLASSES.get(i)));
            else assertEquals(CLASSES.get(i).getName(), lookup.get(CLASSES.get(i)));
        }
        assertEquals(CLASSES.size() / 2, lookup.size());

        lookup.clear();
        assertTrue(lookup.isEmpty());
        assertNull(lookup.get(CLASSES.get(1)));
        // A cleared lookup takes entries again, and another lookup was never touched by it
        lookup.put(String.class, "again");
        assertEquals("again", lookup.get(String.class));
        assertNull(new ClassLookup<String>().get(String.class));
    }

    @Test
    void class_lookup_refuses_null_keys_and_values() {
        var lookup = new ClassLookup<String>();
        assertThrows(NullPointerException.class, () -> lookup.put(null, "x"));
        assertThrows(NullPointerException.class, () -> lookup.put(String.class, null));
        assertThrows(NullPointerException.class, () -> lookup.get(null));
    }

    @Test
    void class_lookup_loses_no_write_when_writers_race() throws Exception {
        var lookup = new ClassLookup<Integer>();
        int threads = 8;
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(threads)) {
            var results = new ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < threads; t++) {
                int offset = t;
                results.add(pool.submit(() -> {
                    start.await();
                    for (int i = offset; i < CLASSES.size(); i += threads) lookup.put(CLASSES.get(i), i);
                    return null;
                }));
            }
            start.countDown();
            for (var r : results) r.get();
        }

        assertEquals(CLASSES.size(), lookup.size());
        for (int i = 0; i < CLASSES.size(); i++) assertEquals(i, lookup.get(CLASSES.get(i)));
    }

    // ------------------------------------------------------------------ KeyLookup

    @Test
    void key_lookup_finds_every_entry_as_it_grows_by_equality() {
        var lookup = new KeyLookup<String, Integer>();
        var expected = new HashMap<String, Integer>();
        for (int i = 0; i < 300; i++) {
            var key = "tenant_" + i;
            assertNull(lookup.put(key, i));
            expected.put(key, i);
        }

        assertEquals(300, lookup.size());
        // Equal strings, never the instances that were stored
        for (int i = 0; i < 300; i++) assertEquals(i, lookup.get(new String(("tenant_" + i).toCharArray())));
        assertNull(lookup.get("tenant_300"));
        assertNull(lookup.get("TENANT_1"));

        var seen = new HashMap<String, Integer>();
        lookup.forEach(seen::put);
        assertEquals(expected, seen);
        assertEquals(expected.keySet(), new HashSet<>(lookup.keys()));
        assertEquals(new HashSet<>(expected.values()), new HashSet<>(lookup.values()));
    }

    /** Keys whose hash codes collide entirely still resolve by equals. */
    private record Collides(String name) {
        @Override
        public int hashCode() {
            return 42;
        }
    }

    @Test
    void key_lookup_resolves_colliding_hash_codes() {
        var lookup = new KeyLookup<Collides, String>();
        for (int i = 0; i < 40; i++) lookup.put(new Collides("k" + i), "v" + i);

        for (int i = 0; i < 40; i++) assertEquals("v" + i, lookup.get(new Collides("k" + i)));
        assertNull(lookup.get(new Collides("k40")));

        assertEquals("v7", lookup.remove(new Collides("k7")));
        assertNull(lookup.get(new Collides("k7")));
        for (int i = 0; i < 40; i++) if (i != 7) assertEquals("v" + i, lookup.get(new Collides("k" + i)));
    }

    @Test
    void key_lookup_put_replaces_and_put_if_absent_keeps_the_first() {
        var lookup = new KeyLookup<String, String>();
        assertNull(lookup.putIfAbsent("a", "first"));
        assertEquals("first", lookup.putIfAbsent("a", "second"));
        assertEquals("first", lookup.put("a", "third"));
        assertEquals("third", lookup.get("a"));
        assertEquals(1, lookup.size());

        assertEquals("built", lookup.computeIfAbsent("b", k -> "built"));
        assertEquals("built", lookup.computeIfAbsent("b", k -> "again"));
        assertNull(lookup.computeIfAbsent("c", k -> null));
        assertFalse(lookup.containsKey("c"));
    }

    @Test
    void key_lookup_removes_conditionally_and_clears() {
        var lookup = new KeyLookup<String, Object>();
        var mine = new Object();
        var theirs = new Object();
        lookup.put("a", mine);

        assertFalse(lookup.remove("a", theirs));
        assertSame(mine, lookup.get("a"));
        assertTrue(lookup.remove("a", mine));
        assertNull(lookup.get("a"));
        assertFalse(lookup.remove("a", mine));

        lookup.put("b", mine);
        lookup.clear();
        assertTrue(lookup.isEmpty());
        assertNull(lookup.get("b"));
    }

    @Test
    void key_lookup_rekey_moves_a_value_in_one_swap() {
        var lookup = new KeyLookup<String, Object>();
        var mapping = new Object();
        var other = new Object();
        lookup.put("old_alias", mapping);
        lookup.put("kept", other);

        lookup.rekey("old_alias", "new_alias", mapping);
        assertNull(lookup.get("old_alias"));
        assertSame(mapping, lookup.get("new_alias"));
        assertSame(other, lookup.get("kept"));

        // The old key is dropped only while it still holds that value
        lookup.rekey("kept", "moved", mapping);
        assertSame(other, lookup.get("kept"));
        assertSame(mapping, lookup.get("moved"));

        // The same key on both sides just stores it
        lookup.rekey("moved", "moved", mapping);
        assertSame(mapping, lookup.get("moved"));
        assertEquals(3, lookup.size());
    }

    @Test
    void key_lookup_loses_no_write_when_writers_race() throws Exception {
        var lookup = new KeyLookup<String, Integer>();
        int threads = 8;
        int perThread = 200;
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(threads)) {
            var results = new ArrayList<java.util.concurrent.Future<?>>();
            for (int t = 0; t < threads; t++) {
                int thread = t;
                results.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) lookup.put("t" + thread + "_" + i, i);
                    return null;
                }));
            }
            start.countDown();
            for (var r : results) r.get();
        }

        assertEquals(threads * perThread, lookup.size());
        for (int t = 0; t < threads; t++) for (int i = 0; i < perThread; i++) assertEquals(i, lookup.get("t" + t + "_" + i));
    }
}
