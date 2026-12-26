package net.jasperfx.events.fetching;

import net.jasperfx.events.Event;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** JasperFx's {@code EventTests/Fetching/AggregateWriteCacheSessionTests.cs}, by name, on its in-memory store. */
class AggregateWriteCacheSessionTests {
    static class Tab {
        int balance;

        Tab() {}

        Tab(int balance) { this.balance = balance; }

        static Tab foldFrom(Tab baseline, List<Integer> amounts) {
            Tab tab = baseline == null ? new Tab() : baseline;
            for (int amount : amounts) tab.balance += amount;
            return tab;
        }
    }

    /** A store that is a list of amounts per stream: just enough to run a fetch, an append and a commit. */
    static class FakeWriteStore {
        final AggregateWriteCache cache;
        private final Map<UUID, List<Integer>> streams = new HashMap<>();

        FakeWriteStore(AggregateWriteCache cache) { this.cache = cache; }

        AggregateCacheKey keyFor(UUID id) { return new AggregateCacheKey(Tab.class, "db-1", "acme", id); }

        List<Integer> stream(UUID id) { return streams.computeIfAbsent(id, x -> new ArrayList<>()); }

        int coldBalance(UUID id) { return stream(id).stream().mapToInt(Integer::intValue).sum(); }

        void write(UUID id, int amount) {
            FakeUnitOfWork work = new FakeUnitOfWork(this);
            work.fetch(id);
            work.appended.add(amount);
            work.commit();
        }
    }

    static class FakeUnitOfWork {
        private final FakeWriteStore store;
        private final AggregateWriteCacheSession writes = new AggregateWriteCacheSession();
        final List<Integer> appended = new ArrayList<>();
        private UUID id;
        private long fetchedVersion;
        Tab aggregate;
        long readFrom;

        FakeUnitOfWork(FakeWriteStore store) { this.store = store; }

        void fetch(UUID id) {
            this.id = id;
            List<Integer> stream = store.stream(id);
            fetchedVersion = stream.size();
            AggregateWriteBaseline<Tab> baseline = writes.takeBaseline(Tab.class, store.cache, store.keyFor(id), fetchedVersion);
            readFrom = baseline.firstVersionToRead();
            aggregate = Tab.foldFrom(baseline.aggregate(), stream.subList((int) baseline.version(), stream.size()));
            writes.register(baseline, aggregate, fetchedVersion);
        }

        void commit() {
            List<Integer> stream = store.stream(id);
            if (!appended.isEmpty() && stream.size() != fetchedVersion) {
                writes.discard();
                throw new IllegalStateException("Concurrency failure");
            }
            stream.addAll(appended);
            appended.clear();
            writes.flush();
        }
    }

    /** Counts what reaches it, and may refuse every write. */
    static class RecordingCache implements AggregateWriteCache {
        boolean failing;
        int writes;

        @Override
        public CachedAggregate take(AggregateCacheKey key) { return null; }

        @Override
        public void store(AggregateCacheKey key, Object aggregate, long version) { writes++; }

        @Override
        public boolean storeIfNewer(AggregateCacheKey key, Object aggregate, long version) {
            writes++;
            if (failing) throw new IllegalStateException("the cache is broken");
            return true;
        }

        @Override
        public void evict(AggregateCacheKey key) { writes++; }
    }

    static class HandingOffSession extends AggregateWriteCacheSession {
        final Map<AggregateCacheKey, Object> published = new HashMap<>();
        boolean failing;

        @Override
        protected void onPublished(AggregateCacheKey key, Object aggregate) {
            published.put(key, aggregate);
            if (failing) throw new IllegalStateException("store bookkeeping failed");
        }
    }

    private final RecentlyUsedAggregateWriteCache theCache = new RecentlyUsedAggregateWriteCache();
    private final FakeWriteStore theStore = new FakeWriteStore(theCache);
    private final AggregateWriteCacheSession theSession = new AggregateWriteCacheSession();
    private final UUID theId = UUID.randomUUID();
    private AggregateCacheKey theKey;

    @BeforeEach
    void oneAmount() {
        theStore.stream(theId).add(100);
        theKey = theStore.keyFor(theId);
    }

    private AggregateWriteBaseline<Tab> take(AggregateWriteCacheSession session, AggregateCacheKey key, long streamVersion) {
        return session.takeBaseline(Tab.class, theCache, key, streamVersion);
    }

    // ---- AggregateWriteBaselineTests ----

    @Test
    void a_miss_reads_the_whole_stream() {
        AggregateWriteBaseline<Tab> baseline = take(theSession, theKey, 5);
        assertFalse(baseline.hasAggregate());
        assertEquals(0, baseline.version());
        assertEquals(1, baseline.firstVersionToRead());
    }

    @Test
    void a_hit_reads_from_after_the_baseline_and_owns_the_instance() {
        Tab tab = new Tab();
        theCache.store(theKey, tab, 3);

        AggregateWriteBaseline<Tab> baseline = take(theSession, theKey, 5);
        assertSame(tab, baseline.aggregate());
        assertEquals(3, baseline.version());
        assertEquals(4, baseline.firstVersionToRead());
        assertNull(theCache.take(theKey));
    }

    @Test
    void a_baseline_exactly_at_the_stream_head_is_usable() {
        theCache.store(theKey, new Tab(), 5);
        assertTrue(take(theSession, theKey, 5).hasAggregate());
    }

    @Test
    void a_baseline_ahead_of_the_stream_is_refused_and_gone() {
        theCache.store(theKey, new Tab(9999), 500);

        AggregateWriteBaseline<Tab> baseline = take(theSession, theKey, 3);
        assertFalse(baseline.hasAggregate());
        assertEquals(1, baseline.firstVersionToRead());
        assertNull(theCache.take(theKey));
    }

    @Test
    void a_fetch_of_a_stream_that_no_longer_exists_removes_its_entry() {
        theCache.store(theKey, new Tab(9999), 10);
        assertFalse(take(theSession, theKey, 0).hasAggregate());
        assertNull(theCache.take(theKey));
    }

    @Test
    void a_take_with_no_stream_version_leaves_the_comparison_to_the_store() {
        theCache.store(theKey, new Tab(), 500);
        AggregateWriteBaseline<Tab> baseline = theSession.takeBaseline(Tab.class, theCache, theKey);
        assertTrue(baseline.hasAggregate());
        assertEquals(500, baseline.version());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void a_baseline_claiming_no_version_is_refused(long version) {
        theCache.store(theKey, new Tab(100), version);
        AggregateWriteBaseline<Tab> baseline = take(theSession, theKey, 5);
        assertFalse(baseline.hasAggregate());
        assertEquals(1, baseline.firstVersionToRead());
    }

    @Test
    void an_entry_of_another_type_is_a_miss_rather_than_a_cast_failure() {
        theCache.store(theKey, "not a tab", 3);
        assertFalse(take(theSession, theKey, 5).hasAggregate());
    }

    @Test
    void a_default_baseline_is_inert() {
        AggregateWriteBaseline<Tab> baseline = AggregateWriteBaseline.uncached();
        assertFalse(baseline.hasAggregate());
        assertEquals(1, baseline.firstVersionToRead());
        assertFalse(baseline.withoutAggregate().hasAggregate());
        theSession.register(baseline, new Tab(), 5);
        assertFalse(theSession.hasPendingWrites());
    }

    @Test
    void events_past_the_baseline_that_the_read_did_not_return_were_archived() {
        theCache.store(theKey, new Tab(), 3);
        assertTrue(take(theSession, theKey, 5).needsArchivalRefetch(List.of(), 5));
    }

    @Test
    void a_read_that_returned_something_or_had_nothing_to_return_is_not_archival() {
        theCache.store(theKey, new Tab(), 5);
        AggregateWriteBaseline<Tab> atHead = take(theSession, theKey, 5);
        assertFalse(atHead.needsArchivalRefetch(List.of(), 5));
        assertFalse(atHead.needsArchivalRefetch(List.of(Event.of("an event")), 7));
        assertFalse(take(theSession, theKey, 5).needsArchivalRefetch(List.of(), 5)); // a miss
    }

    @Test
    void a_baseline_given_up_still_writes_back() {
        theCache.store(theKey, new Tab(), 3);
        AggregateWriteBaseline<Tab> baseline = take(theSession, theKey, 5).withoutAggregate();
        assertFalse(baseline.hasAggregate());
        assertEquals(1, baseline.firstVersionToRead());

        Tab rebuilt = new Tab();
        theSession.register(baseline, rebuilt, 5);
        theSession.flush();
        assertEquals(new CachedAggregate(rebuilt, 5), theCache.take(theKey));
    }

    // ---- nothing reaches the cache before the flush ----

    @Test
    void an_aggregate_is_not_reachable_while_its_caller_still_holds_it() {
        FakeUnitOfWork holder = new FakeUnitOfWork(theStore);
        holder.fetch(theId);
        FakeUnitOfWork other = new FakeUnitOfWork(theStore);
        theStore.stream(theId).add(5);
        other.fetch(theId);

        assertNotSame(holder.aggregate, other.aggregate);
        assertEquals(100, holder.aggregate.balance);
    }

    @Test
    void a_fetch_that_never_commits_leaves_nothing_behind() {
        new FakeUnitOfWork(theStore).fetch(theId);
        assertNull(theCache.take(theKey));
    }

    @Test
    void a_new_stream_stores_nothing() {
        theSession.register(take(theSession, theKey, 0), new Tab(), 0);
        assertFalse(theSession.hasPendingWrites());
    }

    @Test
    void a_null_aggregate_stores_nothing() {
        theSession.register(take(theSession, theKey, 1), null, 1);
        assertFalse(theSession.hasPendingWrites());
    }

    // ---- the entry says what the instance contains ----

    @Test
    void the_events_this_session_appended_are_read_on_the_next_fetch() {
        theStore.write(theId, 10);
        CachedAggregate entry = theCache.take(theKey);
        assertEquals(1, entry.version());
        assertEquals(100, ((Tab) entry.aggregate()).balance);
        theCache.store(theKey, entry.aggregate(), entry.version());

        FakeUnitOfWork next = new FakeUnitOfWork(theStore);
        next.fetch(theId);
        assertEquals(2, next.readFrom);
        assertEquals(theStore.coldBalance(theId), next.aggregate.balance);
    }

    @Test
    void many_rounds_through_the_cache_stay_equal_to_a_cold_fold() {
        for (int round = 1; round <= 20; round++) {
            theStore.write(theId, round);
            FakeUnitOfWork check = new FakeUnitOfWork(theStore);
            check.fetch(theId);
            assertEquals(theStore.coldBalance(theId), check.aggregate.balance);
            check.commit();
        }
    }

    @Test
    void events_another_writer_appended_after_the_baseline_are_folded_on() {
        theStore.write(theId, 10);
        theStore.stream(theId).add(25);
        FakeUnitOfWork next = new FakeUnitOfWork(theStore);
        next.fetch(theId);
        assertEquals(135, next.aggregate.balance);
    }

    @Test
    void advancing_writes_back_the_instance_the_projection_produced() {
        Tab projected = new Tab(110);
        theSession.register(take(theSession, theKey, 1), new Tab(100), 1);
        assertTrue(theSession.advance(theKey, projected, 2));
        theSession.flush();
        assertEquals(new CachedAggregate(projected, 2), theCache.take(theKey));
    }

    @Test
    void only_advancing_moves_the_label() {
        theSession.register(take(theSession, theKey, 4), new Tab(), 4);
        theSession.flush();
        assertEquals(4, theCache.take(theKey).version());
    }

    @Test
    void advancing_a_stream_nothing_registered_is_a_no_op() {
        assertFalse(theSession.advance(theKey, new Tab(), 2));
        theSession.flush();
        assertNull(theCache.take(theKey));
    }

    @Test
    void advancing_never_moves_a_write_backwards() {
        Tab current = new Tab();
        theSession.register(take(theSession, theKey, 5), current, 5);
        assertFalse(theSession.advance(theKey, new Tab(), 3));
        theSession.flush();
        assertEquals(new CachedAggregate(current, 5), theCache.take(theKey));
    }

    @Test
    void an_instance_that_stopped_matching_its_version_can_be_dropped_on_its_own() {
        AggregateCacheKey kept = theStore.keyFor(UUID.randomUUID());
        theSession.register(take(theSession, theKey, 1), new Tab(), 1);
        theSession.register(take(theSession, kept, 1), new Tab(), 1);
        theSession.discard(theKey);
        theSession.flush();
        assertNull(theCache.take(theKey));
        assertEquals(1, theCache.take(kept).version());
    }

    @Test
    void a_second_fetch_of_a_stream_supersedes_the_first() {
        Tab second = new Tab();
        theSession.register(take(theSession, theKey, 1), new Tab(), 1);
        theSession.register(take(theSession, theKey, 1), second, 1);
        theSession.flush();
        assertSame(second, theCache.take(theKey).aggregate());
    }

    // ---- a failed or rolled back commit ----

    @Test
    void a_failed_commit_writes_nothing_back() {
        RecordingCache cache = new RecordingCache();
        theSession.register(theSession.takeBaseline(Tab.class, cache, theKey, 1), new Tab(), 1);
        theSession.discard();
        theSession.flush();
        assertEquals(0, cache.writes);
    }

    @Test
    void the_next_fetch_after_a_lost_race_sees_the_winner_and_not_the_loser() {
        theStore.write(theId, 10);
        FakeUnitOfWork loser = new FakeUnitOfWork(theStore);
        loser.fetch(theId);
        loser.appended.add(500);
        theStore.stream(theId).add(1);
        assertThrows(IllegalStateException.class, loser::commit);

        FakeUnitOfWork next = new FakeUnitOfWork(theStore);
        next.fetch(theId);
        assertEquals(111, next.aggregate.balance);
    }

    @Test
    void a_commit_that_succeeds_after_a_failed_one_does_not_publish_the_failed_ones_entries() {
        AggregateCacheKey other = theStore.keyFor(UUID.randomUUID());
        theSession.register(take(theSession, theKey, 1), new Tab(600), 1);
        theSession.discard();
        theSession.register(take(theSession, other, 1), new Tab(), 1);
        theSession.flush();
        assertNull(theCache.take(theKey));
        assertEquals(1, theCache.take(other).version());
    }

    @Test
    void a_failed_commit_drops_an_advance_that_never_became_true() {
        theSession.register(take(theSession, theKey, 1), new Tab(), 1);
        theSession.advance(theKey, new Tab(600), 2);
        theSession.discard();
        theSession.flush();
        assertNull(theCache.take(theKey));
    }

    @Test
    void a_discarded_baseline_is_not_put_back() {
        theStore.write(theId, 10);
        AggregateWriteBaseline<Tab> baseline = take(theSession, theKey, 2);
        baseline.aggregate().balance = 999;
        theSession.register(baseline, baseline.aggregate(), 2);
        theSession.discard();
        assertNull(theCache.take(theKey));
    }

    @Test
    void an_unrelated_entry_is_untouched_by_a_failed_commit() {
        AggregateCacheKey unrelated = theStore.keyFor(UUID.randomUUID());
        Tab tab = new Tab();
        theCache.store(unrelated, tab, 9);
        theSession.register(take(theSession, theKey, 1), new Tab(), 1);
        theSession.discard();
        assertEquals(new CachedAggregate(tab, 9), theCache.take(unrelated));
    }

    // ---- the flush ----

    @Test
    void a_flush_writes_once() {
        RecordingCache cache = new RecordingCache();
        theSession.register(theSession.takeBaseline(Tab.class, cache, theKey, 1), new Tab(), 1);
        theSession.flush();
        theSession.flush();
        assertEquals(1, cache.writes);
        assertFalse(theSession.hasPendingWrites());
    }

    @Test
    void a_cache_that_throws_cannot_fail_a_commit_that_already_happened() {
        RecordingCache failing = new RecordingCache();
        failing.failing = true;
        AggregateCacheKey other = theStore.keyFor(UUID.randomUUID());
        theSession.register(theSession.takeBaseline(Tab.class, failing, theKey, 1), new Tab(), 1);
        theSession.register(take(theSession, other, 1), new Tab(), 1);

        theSession.flush();
        assertEquals(1, failing.writes);
        assertEquals(1, theCache.take(other).version());
    }

    @Test
    void a_session_hears_about_every_aggregate_it_has_finished_with() {
        HandingOffSession session = new HandingOffSession();
        AggregateCacheKey second = theStore.keyFor(UUID.randomUUID());
        Tab firstTab = new Tab();
        Tab secondTab = new Tab();
        session.register(take(session, theKey, 1), firstTab, 1);
        session.register(take(session, second, 1), secondTab, 1);
        session.flush();

        assertEquals(Set.of(theKey, second), session.published.keySet());
        assertSame(firstTab, session.published.get(theKey));
        assertSame(secondTab, session.published.get(second));
    }

    @Test
    void a_session_hears_about_an_aggregate_the_cache_refused() {
        HandingOffSession session = new HandingOffSession();
        Tab mine = new Tab();
        Tab cached = new Tab();
        session.register(take(session, theKey, 1), mine, 1);
        theCache.store(theKey, cached, 7);
        session.flush();
        assertSame(mine, session.published.get(theKey));
        assertSame(cached, theCache.take(theKey).aggregate());
    }

    @Test
    void a_session_is_handed_the_instance_the_commit_advanced_to() {
        HandingOffSession session = new HandingOffSession();
        Tab projected = new Tab();
        session.register(take(session, theKey, 1), new Tab(), 1);
        assertTrue(session.advance(theKey, projected, 2));
        session.flush();
        assertSame(projected, session.published.get(theKey));
    }

    @Test
    void a_failing_hand_off_does_not_fail_the_flush_or_skip_the_other_keys() {
        HandingOffSession session = new HandingOffSession();
        session.failing = true;
        AggregateCacheKey second = theStore.keyFor(UUID.randomUUID());
        session.register(take(session, theKey, 1), new Tab(), 1);
        session.register(take(session, second, 1), new Tab(), 1);
        session.flush();
        assertEquals(Set.of(theKey, second), session.published.keySet());
    }

    @Test
    void a_key_registered_twice_hands_over_the_last_instance() {
        HandingOffSession session = new HandingOffSession();
        Tab last = new Tab();
        session.register(take(session, theKey, 1), new Tab(), 1);
        session.register(take(session, theKey, 1), last, 2);
        session.flush();
        assertEquals(Map.of(theKey, last), session.published);
    }

    @Test
    void a_discarded_aggregate_was_never_published() {
        HandingOffSession session = new HandingOffSession();
        session.register(take(session, theKey, 1), new Tab(), 1);
        session.discard();
        session.flush();
        assertTrue(session.published.isEmpty());
    }
}
