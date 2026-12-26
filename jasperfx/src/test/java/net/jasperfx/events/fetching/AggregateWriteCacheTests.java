package net.jasperfx.events.fetching;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JasperFx's {@code EventTests/Fetching/AggregateWriteCacheTests.cs}, by name: {@code RecentlyUsedAggregateWriteCacheTests}
 * and {@code AggregateCacheKeyTests}. Its tests of {@code AggregateWriteCacheOptions} are of the store's settings here
 * (marten's {@code AggregateWriteCacheOptionsTests}), and there is no null cache: a type that did not opt in asks none.
 */
class AggregateWriteCacheTests {
    private final RecentlyUsedAggregateWriteCache theCache = new RecentlyUsedAggregateWriteCache();
    private final UUID theId = UUID.randomUUID();

    static class Basket {}

    static class Order {}

    record BasketId(UUID value) {}

    private static AggregateCacheKey keyFor(Object id) {
        return new AggregateCacheKey(Basket.class, "db-1", "*default*", id);
    }

    @Test
    void a_take_against_an_empty_cache_misses() {
        assertNull(theCache.take(keyFor(UUID.randomUUID())));
    }

    @Test
    void store_then_take_hands_back_the_same_instance_and_version() {
        AggregateCacheKey key = keyFor(theId);
        Basket basket = new Basket();
        theCache.store(key, basket, 12);

        CachedAggregate taken = theCache.take(key);
        assertSame(basket, taken.aggregate());
        assertEquals(12, taken.version());
    }

    @Test
    void a_take_removes_the_entry() {
        AggregateCacheKey key = keyFor(theId);
        theCache.store(key, new Basket(), 3);

        assertNotNull(theCache.take(key));
        assertNull(theCache.take(key));
    }

    @Test
    void evict_drops_the_entry() {
        AggregateCacheKey key = keyFor(theId);
        theCache.store(key, new Basket(), 4);
        theCache.evict(key);

        assertNull(theCache.take(key));
    }

    @Test
    void evicting_a_key_that_was_never_stored_is_a_no_op() {
        theCache.evict(keyFor(UUID.randomUUID()));
        assertEquals(0, theCache.size());
    }

    @Test
    void storing_the_same_key_twice_keeps_the_later_version() {
        AggregateCacheKey key = keyFor(theId);
        Basket second = new Basket();
        theCache.store(key, new Basket(), 1);
        theCache.store(key, second, 2);

        CachedAggregate taken = theCache.take(key);
        assertSame(second, taken.aggregate());
        assertEquals(2, taken.version());
    }

    @Test
    void hits_and_misses_are_counted() {
        AggregateCacheKey key = keyFor(theId);
        theCache.store(key, new Basket(), 1);
        theCache.take(key);
        theCache.take(key);

        assertEquals(1, theCache.hits());
        assertEquals(1, theCache.misses());
    }

    @Test
    void the_size_limit_is_honored() {
        RecentlyUsedAggregateWriteCache cache = new RecentlyUsedAggregateWriteCache(5);
        List<AggregateCacheKey> keys = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            keys.add(keyFor(UUID.randomUUID()));
            cache.store(keys.get(i), new Basket(), 1);
            assertTrue(cache.size() <= 5);
        }
        // the ones stored last are the ones kept
        for (int i = 0; i < 50; i++) assertEquals(i >= 45, cache.take(keys.get(i)) != null, "entry " + i);
    }

    @Test
    void an_entry_stored_again_is_the_newest() {
        RecentlyUsedAggregateWriteCache cache = new RecentlyUsedAggregateWriteCache(2);
        cache.store(keyFor("a"), new Basket(), 1);
        cache.store(keyFor("b"), new Basket(), 1);
        assertTrue(cache.storeIfNewer(keyFor("a"), new Basket(), 2));
        cache.store(keyFor("c"), new Basket(), 1);

        assertNull(cache.take(keyFor("b")));
        assertNotNull(cache.take(keyFor("a")));
    }

    @Test
    void a_size_limit_with_no_room_for_an_entry_is_rejected() {
        assertThrows(IllegalArgumentException.class, () -> new RecentlyUsedAggregateWriteCache(0));
        assertThrows(IllegalArgumentException.class, () -> new RecentlyUsedAggregateWriteCache(-1));
    }

    @Test
    void storing_a_null_aggregate_is_rejected() {
        assertThrows(NullPointerException.class, () -> theCache.store(keyFor(theId), null, 1));
    }

    /** The one-step {@code storeIfNewer} of the default cache, and the interface's own over take and store. */
    @Test
    void a_later_version_in_the_cache_is_kept_and_an_equal_one_replaced() {
        for (AggregateWriteCache cache : List.of(theCache, new TakeAndStore())) {
            AggregateCacheKey key = keyFor(theId);
            Basket seven = new Basket();
            cache.store(key, seven, 7);

            assertFalse(cache.storeIfNewer(key, new Basket(), 5));
            assertSame(seven, cache.take(key).aggregate());

            cache.store(key, seven, 7);
            Basket another = new Basket();
            assertTrue(cache.storeIfNewer(key, another, 7));
            assertSame(another, cache.take(key).aggregate());
        }
    }

    /** What the contract rests on: whatever the number of callers, one of them is handed the instance. */
    @Test
    void of_many_callers_exactly_one_is_handed_an_entry() throws Exception {
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 200; round++) {
                AggregateCacheKey key = keyFor(round);
                theCache.store(key, new Basket(), 1);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<CachedAggregate>> takes = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    takes.add(threads.submit(() -> {
                        start.await();
                        return theCache.take(key);
                    }));
                }
                start.countDown();
                int handed = 0;
                for (Future<CachedAggregate> take : takes) if (take.get() != null) handed++;
                assertEquals(1, handed);
            }
        }
    }

    // ---- AggregateCacheKeyTests ----

    @Test
    void the_same_four_parts_are_the_same_key() {
        assertEquals(new AggregateCacheKey(Basket.class, "db-1", "acme", theId), new AggregateCacheKey(Basket.class, "db-1", "acme", theId));
    }

    @Test
    void a_different_tenant_is_a_different_key() {
        assertNotEquals(new AggregateCacheKey(Basket.class, "db-1", "acme", theId), new AggregateCacheKey(Basket.class, "db-1", "globex", theId));
    }

    @Test
    void a_different_database_is_a_different_key() {
        assertNotEquals(new AggregateCacheKey(Basket.class, "db-1", "acme", theId), new AggregateCacheKey(Basket.class, "db-2", "acme", theId));
    }

    @Test
    void a_different_document_type_is_a_different_key() {
        assertNotEquals(new AggregateCacheKey(Basket.class, "db-1", "acme", theId), new AggregateCacheKey(Order.class, "db-1", "acme", theId));
    }

    @Test
    void a_different_identity_is_a_different_key() {
        assertNotEquals(new AggregateCacheKey(Basket.class, "db-1", "acme", theId), new AggregateCacheKey(Basket.class, "db-1", "acme", UUID.randomUUID()));
    }

    @Test
    void boxed_identities_compare_structurally() {
        assertEquals(new AggregateCacheKey(Basket.class, "db-1", "acme", "basket-1"),
                new AggregateCacheKey(Basket.class, "db-1", "acme", new StringBuilder("basket").append("-1").toString()));
        assertEquals(new AggregateCacheKey(Basket.class, "db-1", "acme", new BasketId(theId)),
                new AggregateCacheKey(Basket.class, "db-1", "acme", new BasketId(theId)));
    }

    /** An implementation with nothing but the four methods it has to write. */
    private static final class TakeAndStore implements AggregateWriteCache {
        private final java.util.Map<AggregateCacheKey, CachedAggregate> entries = new java.util.HashMap<>();

        @Override
        public CachedAggregate take(AggregateCacheKey key) { return entries.remove(key); }

        @Override
        public void store(AggregateCacheKey key, Object aggregate, long version) { entries.put(key, new CachedAggregate(aggregate, version)); }

        @Override
        public void evict(AggregateCacheKey key) { entries.remove(key); }
    }
}
