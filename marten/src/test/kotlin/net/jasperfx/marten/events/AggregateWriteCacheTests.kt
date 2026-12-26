package net.jasperfx.marten.events

import net.jasperfx.ConcurrencyException
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventStream
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.fetching.AggregateCacheKey
import net.jasperfx.events.fetching.AggregateWriteCache
import net.jasperfx.events.fetching.CachedAggregate
import net.jasperfx.events.fetching.RecentlyUsedAggregateWriteCache
import net.jasperfx.marten.CommandPipeline
import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.IsolationLevel
import net.jasperfx.marten.SessionHandler
import net.jasperfx.marten.SessionOptions
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.compliance.batched
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.WireCounter
import net.jasperfx.projections.Aggregate
import net.jasperfx.projections.ProjectionLifecycle
import net.jasperfx.projections.SingleStreamProjection
import net.jasperfx.projections.SnapshotLifecycle
import net.jasperfx.weasel.CallerOwnedTransaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Marten's `MartenTestAggregateWriteCache`: a cache without a limit whose entries a test reads and replaces. */
internal class TestAggregateWriteCache : AggregateWriteCache {
    private val entries = ConcurrentHashMap<AggregateCacheKey, CachedAggregate>()
    private val hitCount = AtomicInteger()
    private val missCount = AtomicInteger()
    val hits: Int get() = hitCount.get()
    val misses: Int get() = missCount.get()
    val keys: Set<AggregateCacheKey> get() = entries.keys

    override fun take(key: AggregateCacheKey): CachedAggregate? =
        entries.remove(key).also { (if (it == null) missCount else hitCount).incrementAndGet() }

    override fun store(key: AggregateCacheKey, aggregate: Any, version: Long) { entries[key] = CachedAggregate(aggregate, version) }

    override fun storeIfNewer(key: AggregateCacheKey, aggregate: Any, version: Long): Boolean {
        val mine = CachedAggregate(aggregate, version)
        return entries.merge(key, mine) { existing, offered -> if (existing.version() > offered.version()) existing else offered } === mine
    }

    override fun evict(key: AggregateCacheKey) { entries.remove(key) }

    fun singleKey(): AggregateCacheKey = entries.keys.single()
    fun singleEntry(): CachedAggregate = entries.values.single()
}

/** Marten's `Bug6086Tally`, which also counts the events applied to any of them: what a fetch replays. */
@Aggregate
class Bug6086Tally {
    var id: UUID = UUID(0L, 0L)
    var version: Int = 0
    var aCount: Int = 0
    var bCount: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: AEvent) { aCount++; applied.incrementAndGet() }
    @Suppress("UNUSED_PARAMETER") fun apply(e: BEvent) { bCount++; applied.incrementAndGet() }

    companion object {
        /** One test at a time runs in a test JVM. */
        val applied = AtomicInteger()
    }
}

/** Marten's `ImmutableTally`: its `apply` answers with a new instance and leaves the one it was called on as it was. */
@Aggregate
class ImmutableTally {
    var id: UUID = UUID(0L, 0L)
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: BEvent): ImmutableTally = ImmutableTally().also { it.id = id; it.count = count + 1 }

    companion object {
        @JvmStatic
        @Suppress("UNUSED_PARAMETER") fun create(e: AEvent): ImmutableTally = ImmutableTally()
    }
}

data class NamedEvent2(val name: String)

/** Marten's `TestAggregate`: replaced by every event. */
class TestAggregate(val name: String) {
    var streamKey: String = ""
}

class TestProjection2 : SingleStreamProjection<TestAggregate, String, Any>() {
    override fun evolve(snapshot: TestAggregate?, id: String, event: EventEnvelope<*>): TestAggregate =
        TestAggregate((event.data() as NamedEvent2).name).also { it.streamKey = id }
}

class Bug6147Bumped

@Aggregate
class Bug6147Counter {
    var id: UUID = UUID(0L, 0L)
    var count: Int = 0

    @Suppress("UNUSED_PARAMETER") fun apply(e: Bug6147Bumped) { count++ }
}

private fun someA(id: UUID, count: Int) = SimpleAggregate().also { it.id = id; it.aCount = count }

/** What the write-cache suites share: a store with a type opted in on a cache the test reads. */
abstract class AggregateWriteCacheContext(schema: String) : OneOffConfigurationsContext(schema) {
    internal val theCache = TestAggregateWriteCache()
    internal val rows = TestRows({ dataSource() }, { schemaName })

    internal fun cachedStore(type: Class<*>, inline: Boolean, configure: (StoreOptions.Builder) -> Unit = {}): DocumentStore = storeOptions { options ->
        if (inline) options.projections { it.snapshot(type, SnapshotLifecycle.INLINE) }
        options.events { it.aggregateWriteCache(theCache).cacheAggregatesForWriting(type) }
        configure(options)
    }

    /** One session of its own, closed after [work]. */
    protected fun <T> inSession(work: (DocumentSession) -> T): T = store.lightweightSession().use(work)

    protected fun started(type: Class<*>, vararg events: Any): UUID = UUID.randomUUID().also { id ->
        inSession { it.events.startStream(type, id, *events); it.saveChanges() }
    }

    protected fun append(streamId: UUID, vararg events: Any) = inSession { it.events.append(streamId, *events); it.saveChanges() }

    /** Marten's `ArchiveStream`, as the rows it leaves: the JVM has no archiving yet. */
    protected fun archive(streamId: UUID) {
        rows.update("mt_events", "is_archived = true", "where stream_id = ?", streamId)
        rows.update("mt_streams", "is_archived = true", "where id = ?", streamId)
    }

    /** Marten's `TombstoneStream`: the stream and its events are gone. */
    protected fun tombstone(streamId: UUID) {
        rows.delete("mt_events", "where stream_id = ?", streamId)
        rows.delete("mt_streams", "where id = ?", streamId)
    }
}

/** Marten's `FetchForWriting/caching_live_aggregates_for_writing.cs`, by name. */
class CachingLiveAggregatesForWritingTests : AggregateWriteCacheContext("events_cache_live") {
    private fun useCachedLiveAggregates(configure: (StoreOptions.Builder) -> Unit = {}) = cachedStore(SimpleAggregate::class.java, false, configure)

    private fun startStream(vararg events: Any): UUID = started(SimpleAggregate::class.java, *events)

    private fun warmUp(streamId: UUID) = inSession { it.events.fetchForWriting<SimpleAggregate>(streamId); it.saveChanges() }

    @Test
    fun cold_fetch_matches_the_uncached_aggregate_and_seeds_the_cache() {
        useCachedLiveAggregates()
        val streamId = startStream(AEvent(), BEvent(), BEvent(), CEvent())
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(0, theCache.hits)
            assertEquals(1, theCache.misses)
            assertEquals(4L, stream.currentVersion())
            val aggregate = stream.aggregate()!!
            assertEquals(listOf(1, 2, 1), listOf(aggregate.aCount, aggregate.bCount, aggregate.cCount))
            assertEquals(streamId, aggregate.id)
            assertTrue(theCache.keys.isEmpty())

            session.saveChanges()
            assertEquals(4L, theCache.singleEntry().version())
            assertSame(aggregate, theCache.singleEntry().aggregate())
        }
    }

    @Test
    fun a_cache_hit_folds_only_the_events_after_the_cached_version() {
        useCachedLiveAggregates()
        val streamId = startStream(AEvent(), AEvent(), AEvent())
        warmUp(streamId)
        // 5 is a fetch that read the whole stream; only events 4 and 5 on the cached aggregate give 102
        theCache.store(theCache.singleKey(), someA(streamId, 100), 3)
        append(streamId, AEvent(), AEvent())

        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(1, theCache.hits)
            assertEquals(5L, stream.currentVersion())
            assertEquals(102, stream.aggregate()!!.aCount)
            assertEquals(5, stream.aggregate()!!.version)
            session.saveChanges()
        }
        assertEquals(5L, theCache.singleEntry().version())
        assertEquals(102, (theCache.singleEntry().aggregate() as SimpleAggregate).aCount)
    }

    @Test
    fun an_exclusive_fetch_uses_the_cache_too() {
        useCachedLiveAggregates()
        val streamId = startStream(AEvent(), AEvent(), AEvent())
        warmUp(streamId)
        theCache.store(theCache.singleKey(), someA(streamId, 100), 3)

        inSession { session ->
            val stream = session.events.fetchForExclusiveWriting<SimpleAggregate>(streamId)
            assertEquals(1, theCache.hits)
            assertEquals(3L, stream.currentVersion())
            assertEquals(100, stream.aggregate()!!.aCount)
            stream.appendOne(AEvent())
            session.saveChanges()
        }
        // the held transaction is over once it has committed, so the aggregate is cached
        assertEquals(3L, theCache.singleEntry().version())
    }

    @Test
    fun a_stale_entry_still_yields_the_correct_aggregate() {
        useCachedLiveAggregates()
        val streamId = startStream(AEvent(), AEvent(), AEvent())
        warmUp(streamId)
        append(streamId, BEvent(), BEvent(), CEvent())

        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(1, theCache.hits)
            assertEquals(6L, stream.currentVersion())
            val aggregate = stream.aggregate()!!
            assertEquals(listOf(3, 2, 1), listOf(aggregate.aCount, aggregate.bCount, aggregate.cCount))
        }
    }

    @Test
    fun optimistic_concurrency_still_fires_against_a_warm_cache() {
        useCachedLiveAggregates()
        val streamId = startStream(AEvent(), AEvent(), AEvent())
        warmUp(streamId)
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(1, theCache.hits)
            stream.appendOne(EEvent())
            append(streamId, EEvent())
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { session.saveChanges() }
        }
        assertTrue(theCache.keys.isEmpty())
    }

    @Test
    fun a_cache_ahead_of_the_database_falls_back_to_the_uncached_path() {
        useCachedLiveAggregates()
        val streamId = startStream(AEvent(), AEvent(), AEvent())
        warmUp(streamId)
        theCache.store(theCache.singleKey(), someA(streamId, 100), 99)
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(3L, stream.currentVersion())
            assertEquals(3, stream.aggregate()!!.aCount)
            session.saveChanges()
        }
        assertEquals(3L, theCache.singleEntry().version())
        assertEquals(3, (theCache.singleEntry().aggregate() as SimpleAggregate).aCount)
    }

    @Test
    fun an_archived_stream_is_not_served_from_the_cache() {
        useCachedLiveAggregates()
        val streamId = startStream(AEvent(), AEvent(), AEvent())
        warmUp(streamId)
        assertEquals(1, theCache.keys.size)
        archive(streamId)
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(1, theCache.hits)
            assertNull(stream.aggregate())
            assertEquals(3L, stream.currentVersion())
        }
    }

    @Test
    fun a_tombstoned_stream_is_not_served_from_the_cache() {
        useCachedLiveAggregates()
        val streamId = startStream(AEvent(), AEvent(), AEvent())
        warmUp(streamId)
        tombstone(streamId)
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertNull(stream.aggregate())
            assertEquals(0L, stream.currentVersion())
        }
    }

    @Test
    fun folding_this_sessions_own_events_in_session_does_not_reach_the_cache() {
        useCachedLiveAggregates { options -> options.events { it.useIdentityMapForAggregates(true) } }
        val streamId = startStream(AEvent(), AEvent(), AEvent())
        inSession { session ->
            session.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(AEvent())
            assertEquals(4, session.events.fetchLatest<SimpleAggregate>(streamId)!!.aCount)
            session.saveChanges()
        }
        inSession { session ->
            val again = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(4L, again.currentVersion())
            assertEquals(4, again.aggregate()!!.aCount)
        }
    }

    @Test
    fun cached_aggregates_do_not_leak_across_tenants() {
        useCachedLiveAggregates { options -> options.events { it.tenancyStyle(TenancyStyle.CONJOINED) } }
        val streamId = UUID.randomUUID()
        store.lightweightSession("one").use { it.events.startStream(SimpleAggregate::class.java, streamId, AEvent(), AEvent(), AEvent()); it.saveChanges() }
        store.lightweightSession("two").use { it.events.startStream(SimpleAggregate::class.java, streamId, BEvent(), BEvent()); it.saveChanges() }
        for (tenant in listOf("one", "two", "one", "two")) {
            store.lightweightSession(tenant).use { session ->
                val aggregate = session.events.fetchForWriting<SimpleAggregate>(streamId).aggregate()!!
                assertEquals(if (tenant == "one") listOf(3, 0) else listOf(0, 2), listOf(aggregate.aCount, aggregate.bCount))
                session.saveChanges()
            }
        }
        assertEquals(2, theCache.hits)
        assertEquals(listOf("one", "two"), theCache.keys.map { it.tenantId() }.sorted())
    }

    @Test
    fun caching_is_off_unless_the_aggregate_type_opts_in() {
        storeOptions { options -> options.events { it.aggregateWriteCache(theCache) } }
        val streamId = startStream(AEvent(), AEvent())
        inSession { session ->
            session.events.fetchForWriting<SimpleAggregate>(streamId)
            session.saveChanges()
            session.events.fetchForWriting<SimpleAggregate>(streamId)
        }
        assertEquals(listOf(0, 0, 0), listOf(theCache.hits, theCache.misses, theCache.keys.size))
    }

    // =========== The JVM's own

    /** Some of the events after the cached version were archived, and the stream was not: none of them is applied. */
    @Test
    fun events_archived_behind_the_cached_version_are_not_missed() {
        useCachedLiveAggregates()
        val streamId = startStream(AEvent(), AEvent())
        warmUp(streamId)
        theCache.store(theCache.singleKey(), someA(streamId, 100), 2)
        append(streamId, AEvent(), AEvent())
        rows.update("mt_events", "is_archived = true", "where stream_id = ? and version > 2", streamId)
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(4L, stream.currentVersion())
            assertEquals(2, stream.aggregate()!!.aCount, "the whole stream was read, not the cached aggregate taken for version 4")
        }
    }

    @Test
    fun streams_named_by_a_string_are_cached_by_their_key() {
        storeOptions { options ->
            options.events {
                it.streamIdentity(StreamIdentity.AS_STRING).aggregateWriteCache(theCache).cacheAggregatesForWriting(SimpleAggregateAsString::class.java)
            }
        }
        val key = "it's/" + UUID.randomUUID()
        inSession { it.events.startStream(SimpleAggregateAsString::class.java, key, AEvent(), AEvent()); it.saveChanges() }
        inSession { it.events.fetchForWriting<SimpleAggregateAsString>(key).appendOne(BEvent()); it.saveChanges() }
        assertEquals(key, theCache.singleKey().id())
        (theCache.singleEntry().aggregate() as SimpleAggregateAsString).aCount = 100
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregateAsString>(key)
            assertEquals(3L, stream.currentVersion())
            assertEquals(listOf(100, 1), listOf(stream.aggregate()!!.aCount, stream.aggregate()!!.bCount))
        }
    }
}

/** Marten's `FetchForWriting/caching_inline_aggregates_for_writing.cs`, by name. */
class CachingInlineAggregatesForWritingTests : AggregateWriteCacheContext("events_cache_inline") {
    private fun useCachedInlineSnapshots(configure: (StoreOptions.Builder) -> Unit = {}) = cachedStore(SimpleAggregate::class.java, true, configure)

    private fun startStream(vararg events: Any): UUID = started(SimpleAggregate::class.java, *events)

    private fun warmUp(streamId: UUID) = inSession { it.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(AEvent()); it.saveChanges() }

    private fun assertAsAggregatedLive(session: DocumentSession, streamId: UUID, actual: SimpleAggregate?) {
        val expected = session.events.aggregateStream<SimpleAggregate>(streamId)!!
        assertNotNull(actual)
        assertEquals(listOf(expected.aCount, expected.bCount, expected.cCount), listOf(actual!!.aCount, actual.bCount, actual.cCount))
    }

    @Test
    fun cold_fetch_misses_and_seeds_the_cache_only_after_the_commit() {
        useCachedInlineSnapshots()
        val streamId = startStream(AEvent(), BEvent(), BEvent())
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(listOf(0, 1), listOf(theCache.hits, theCache.misses))
            assertTrue(theCache.keys.isEmpty())
            stream.appendOne(CEvent())
            session.saveChanges()
        }
        assertEquals(4L, theCache.singleEntry().version())
    }

    @Test
    fun a_cache_hit_returns_the_same_aggregate_as_the_uncached_path() {
        useCachedInlineSnapshots()
        val streamId = startStream(AEvent(), BEvent(), BEvent(), CEvent())
        warmUp(streamId)
        assertEquals(1, theCache.keys.size)
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(1, theCache.hits)
            assertEquals(5L, stream.currentVersion())
            assertAsAggregatedLive(session, streamId, stream.aggregate())
            // every member a load reads into the document, the revision from its column among them
            val loaded = store.querySession().use { it.load(SimpleAggregate::class.java, streamId)!! }
            assertEquals(listOf(loaded.id, loaded.version), listOf(stream.aggregate()!!.id, stream.aggregate()!!.version))
        }
    }

    @Test
    fun a_stale_entry_falls_back_to_the_database_rather_than_returning_it() {
        useCachedInlineSnapshots()
        val streamId = startStream(AEvent(), BEvent())
        warmUp(streamId)
        append(streamId, CEvent(), CEvent(), CEvent())
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(6L, stream.currentVersion())
            assertAsAggregatedLive(session, streamId, stream.aggregate())
        }
    }

    @Test
    fun a_failed_commit_leaves_no_entry_behind() {
        useCachedInlineSnapshots()
        val streamId = startStream(AEvent(), BEvent())
        warmUp(streamId)
        assertEquals(3L, theCache.singleEntry().version())
        inSession { doomed ->
            doomed.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(CEvent())
            append(streamId, CEvent())
            assertThrows(ConcurrencyException::class.java) { doomed.saveChanges() }
        }
        assertTrue(theCache.keys.isEmpty())
        inSession { assertAsAggregatedLive(it, streamId, it.events.fetchForWriting<SimpleAggregate>(streamId).aggregate()) }
    }

    @Test
    fun repeated_fetch_write_rounds_stay_correct_across_many_hits() {
        useCachedInlineSnapshots()
        val streamId = startStream(AEvent())
        repeat(12) {
            inSession { session ->
                val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
                stream.appendOne(BEvent())
                stream.appendOne(CEvent())
                session.saveChanges()
            }
        }
        inSession { session ->
            val actual = session.load(SimpleAggregate::class.java, streamId)!!
            assertAsAggregatedLive(session, streamId, actual)
            assertEquals(listOf(12, 12), listOf(actual.bCount, actual.cCount))
        }
        assertEquals(11, theCache.hits)
    }

    @Test
    fun two_sessions_racing_one_stream_leave_exactly_one_entry_at_the_winning_version() {
        useCachedInlineSnapshots()
        val streamId = startStream(AEvent(), BEvent())
        warmUp(streamId)
        assertEquals(3L, theCache.singleEntry().version())
        inSession { winner ->
            inSession { loser ->
                val winnerStream = winner.events.fetchForWriting<SimpleAggregate>(streamId)
                val loserStream = loser.events.fetchForWriting<SimpleAggregate>(streamId)
                assertEquals(1, theCache.hits)
                assertTrue(theCache.keys.isEmpty())
                assertNotSame(winnerStream.aggregate(), loserStream.aggregate())
                winnerStream.appendOne(CEvent())
                loserStream.appendOne(CEvent())
                winner.saveChanges()
                assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { loser.saveChanges() }
            }
        }
        assertEquals(4L, theCache.singleEntry().version())
        assertEquals(1, (theCache.singleEntry().aggregate() as SimpleAggregate).cCount)
        inSession { next ->
            val stream = next.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(2, theCache.hits)
            assertEquals(4L, stream.currentVersion())
            assertEquals(listOf(2, 1), listOf(stream.aggregate()!!.aCount, stream.aggregate()!!.cCount))
        }
    }

    @Test
    fun entries_do_not_cross_between_sessions_committing_different_streams() {
        useCachedInlineSnapshots()
        val first = startStream(AEvent())
        val second = startStream(BEvent(), BEvent())
        inSession { a ->
            inSession { b ->
                a.events.fetchForWriting<SimpleAggregate>(first).appendOne(CEvent())
                b.events.fetchForWriting<SimpleAggregate>(second).appendOne(CEvent())
                a.saveChanges()
                b.saveChanges()
            }
        }
        assertEquals(2, theCache.keys.size)
        inSession { next ->
            val again = next.events.fetchForWriting<SimpleAggregate>(first)
            assertEquals(2L, again.currentVersion())
            assertEquals(listOf(1, 0, 1), listOf(again.aggregate()!!.aCount, again.aggregate()!!.bCount, again.aggregate()!!.cCount))
        }
    }

    // =========== Marten: FetchForWriting/aggregate_write_cache_session.cs. Its two tests on asynchronous snapshots assert
    // nothing of that lifecycle, and are here on both of the ones the JVM has.

    @Test
    fun inline_write_back_is_the_projected_instance_when_apply_returns_a_new_one() {
        cachedStore(ImmutableTally::class.java, true) { options -> options.events { it.useIdentityMapForAggregates(false) } }
        val streamId = started(ImmutableTally::class.java, AEvent())
        inSession { session ->
            val stream = session.events.fetchForWriting<ImmutableTally>(streamId)
            assertEquals(0, stream.aggregate()!!.count)
            stream.appendOne(BEvent())
            session.saveChanges()
        }
        assertEquals(2L, theCache.singleEntry().version())
        inSession { session ->
            val again = session.events.fetchForWriting<ImmutableTally>(streamId)
            assertEquals(1, theCache.hits)
            assertEquals(2L, again.currentVersion())
            assertEquals(1, again.aggregate()!!.count)
        }
    }

    // =========== The JVM's own

    /** A snapshot the save deleted, or the application stored beside the projection, is not what the cache would answer with. */
    @Test
    fun a_snapshot_the_application_stored_itself_is_not_cached() {
        useCachedInlineSnapshots()
        val streamId = startStream(AEvent())
        inSession { session ->
            session.events.fetchForWriting<SimpleAggregate>(streamId)
            session.store(someA(streamId, 7))
            session.saveChanges()
        }
        assertTrue(theCache.keys.isEmpty())
        inSession { assertEquals(7, it.events.fetchForWriting<SimpleAggregate>(streamId).aggregate()!!.aCount) }
    }

    /** An instance the session held before the fetch may be behind the stream, and nobody has checked it. */
    @Test
    fun an_aggregate_the_session_held_before_the_fetch_is_not_cached() {
        useCachedInlineSnapshots()
        val streamId = startStream(AEvent())
        store.identitySession().use { session ->
            val held = session.load(SimpleAggregate::class.java, streamId)!!
            append(streamId, AEvent())
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertSame(held, stream.aggregate())
            session.saveChanges()
        }
        assertEquals(listOf(0, 0, 0), listOf(theCache.hits, theCache.misses, theCache.keys.size))
        inSession { assertEquals(2, it.events.fetchForWriting<SimpleAggregate>(streamId).aggregate()!!.aCount) }
    }
}

/** Marten's `ProjectionLifecycle` rows the JVM has. */
enum class CachedPlan(val inline: Boolean) { LIVE(false), INLINE(true) }

enum class FetchPath { EXPECTED_VERSION, BATCHED, BATCHED_WITH_EXPECTED_VERSION, BATCHED_EXCLUSIVE, FETCH_MANY }

/** Marten's `FetchForWriting/caching_aggregates_on_every_fetch_for_writing_path.cs`, by name, live and inline. */
class CachingAggregatesOnEveryFetchForWritingPathTests : AggregateWriteCacheContext("events_cache_paths") {
    companion object {
        @JvmStatic
        fun everyPath(): List<Array<Any>> = CachedPlan.entries.flatMap { plan -> FetchPath.entries.map { arrayOf<Any>(plan, it) } }

        @JvmStatic
        fun expectedVersionPaths(): List<Array<Any>> = CachedPlan.entries.flatMap { plan ->
            listOf(FetchPath.EXPECTED_VERSION, FetchPath.BATCHED_WITH_EXPECTED_VERSION).map { arrayOf<Any>(plan, it) }
        }
    }

    private fun configure(plan: CachedPlan, more: (StoreOptions.Builder) -> Unit = {}) = cachedStore(Bug6086Tally::class.java, plan.inline, more)

    private fun fetch(session: DocumentSession, path: FetchPath, streamId: UUID, expected: Long): EventStream<Bug6086Tally> = when (path) {
        FetchPath.EXPECTED_VERSION -> session.events.fetchForWriting(Bug6086Tally::class.java, streamId, expected)
        FetchPath.FETCH_MANY -> session.events.fetchManyForWriting(Bug6086Tally::class.java, listOf(streamId)).single()
        FetchPath.BATCHED -> session.batched { it.fetchForWriting(Bug6086Tally::class.java, streamId) }
        FetchPath.BATCHED_WITH_EXPECTED_VERSION -> session.batched { it.fetchForWriting(Bug6086Tally::class.java, streamId, expected) }
        FetchPath.BATCHED_EXCLUSIVE -> session.batched { it.fetchForExclusiveWriting(Bug6086Tally::class.java, streamId) }
    }

    private fun startStream(count: Int): UUID = started(Bug6086Tally::class.java, *Array<Any>(count) { AEvent() })

    private fun warmUp(path: FetchPath, streamId: UUID, version: Long) =
        inSession { fetch(it, path, streamId, version).appendOne(BEvent()); it.saveChanges() }

    private fun tally(streamId: UUID, a: Int, b: Int = 0) = Bug6086Tally().also { it.id = streamId; it.aCount = a; it.bCount = b }

    private fun assertCounts(a: Int, b: Int, actual: Bug6086Tally?) = assertEquals(listOf(a, b), listOf(actual!!.aCount, actual.bCount))

    @ParameterizedTest
    @MethodSource("everyPath")
    fun each_hop_of_a_chain_is_served_from_the_cache(plan: CachedPlan, path: FetchPath) {
        configure(plan)
        val streamId = startStream(10)
        val replayed = ArrayList<Int>()
        for (hop in 0 until 6) {
            inSession { session ->
                val before = Bug6086Tally.applied.get()
                val stream = fetch(session, path, streamId, 10L + 2 * hop)
                replayed.add(Bug6086Tally.applied.get() - before)
                assertCounts(10 + hop, hop, stream.aggregate())
                assertEquals(10L + 2 * hop, stream.currentVersion())
                stream.appendMany(AEvent(), BEvent())
                session.saveChanges()
            }
        }
        assertEquals(5, theCache.hits)
        // Marten's events_replayed: the first hop reads the whole stream, every one after it the two events before it
        assertEquals(if (plan.inline) listOf(0, 0, 0, 0, 0, 0) else listOf(10, 2, 2, 2, 2, 2), replayed)
    }

    @ParameterizedTest
    @MethodSource("everyPath")
    fun a_cache_hit_folds_onto_the_cached_aggregate(plan: CachedPlan, path: FetchPath) {
        configure(plan)
        val streamId = startStream(3)
        warmUp(path, streamId, 3)
        theCache.store(theCache.singleKey(), tally(streamId, 100), theCache.singleEntry().version())
        if (!plan.inline) append(streamId, AEvent(), AEvent())
        val expected = if (plan.inline) 100 else 102
        val version = if (plan.inline) 4L else 6L
        inSession { session ->
            val stream = fetch(session, path, streamId, version)
            assertEquals(1, theCache.hits)
            assertEquals(version, stream.currentVersion())
            assertEquals(expected, stream.aggregate()!!.aCount)
            stream.appendOne(AEvent())
            session.saveChanges()
        }
        assertEquals(if (plan.inline) expected + 1 else expected, (theCache.singleEntry().aggregate() as Bug6086Tally).aCount)
        assertEquals(if (plan.inline) version + 1 else version, theCache.singleEntry().version())
    }

    @ParameterizedTest
    @MethodSource("everyPath")
    fun a_cache_ahead_of_the_stream_is_not_used(plan: CachedPlan, path: FetchPath) {
        configure(plan)
        val streamId = startStream(3)
        warmUp(path, streamId, 3)
        theCache.store(theCache.singleKey(), tally(streamId, 100), 99)
        inSession { session ->
            val stream = fetch(session, path, streamId, 4)
            assertEquals(1, theCache.hits)
            assertEquals(4L, stream.currentVersion())
            assertCounts(3, 1, stream.aggregate())
            stream.appendOne(AEvent())
            session.saveChanges()
        }
        val healed = theCache.singleEntry()
        assertEquals(if (plan.inline) 5L else 4L, healed.version())
        assertEquals(if (plan.inline) 4 else 3, (healed.aggregate() as Bug6086Tally).aCount)
    }

    @ParameterizedTest
    @MethodSource("everyPath")
    fun a_stale_entry_still_yields_the_correct_aggregate(plan: CachedPlan, path: FetchPath) {
        configure(plan)
        val streamId = startStream(3)
        warmUp(path, streamId, 3)
        append(streamId, AEvent(), BEvent(), AEvent())
        inSession { session ->
            val stream = fetch(session, path, streamId, 7)
            assertEquals(1, theCache.hits)
            assertEquals(7L, stream.currentVersion())
            assertCounts(5, 2, stream.aggregate())
        }
    }

    @ParameterizedTest
    @MethodSource("expectedVersionPaths")
    fun the_expected_version_is_checked_against_the_stream_not_the_cache(plan: CachedPlan, path: FetchPath) {
        configure(plan)
        val streamId = startStream(3)
        warmUp(path, streamId, 3)
        val key = theCache.singleKey()
        theCache.store(key, tally(streamId, 3, 1), 4)
        append(streamId, AEvent())
        inSession { session -> assertThrows(ConcurrencyException::class.java) { fetch(session, path, streamId, 4) } }

        theCache.store(key, tally(streamId, 3, 1), 4)
        inSession { session ->
            val stream = fetch(session, path, streamId, 5)
            assertEquals(5L, stream.currentVersion())
            assertCounts(4, 1, stream.aggregate())
        }
        assertEquals(2, theCache.hits)
    }

    @ParameterizedTest
    @MethodSource("everyPath")
    fun cached_aggregates_do_not_cross_tenants(plan: CachedPlan, path: FetchPath) {
        configure(plan) { options ->
            options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
            options.document(Bug6086Tally::class.java) { it.multiTenanted() }
        }
        val streamId = UUID.randomUUID()
        val first = mapOf("one" to 3, "two" to 5)
        for ((tenant, count) in first) {
            store.lightweightSession(tenant).use { it.events.startStream(Bug6086Tally::class.java, streamId, *Array<Any>(count) { AEvent() }); it.saveChanges() }
        }
        val appended = hashMapOf("one" to 0, "two" to 0)
        for (tenant in listOf("one", "two", "one", "two", "one", "two")) {
            store.lightweightSession(tenant).use { session ->
                val stream = fetch(session, path, streamId, (first[tenant]!! + appended[tenant]!!).toLong())
                assertCounts(first[tenant]!!, appended[tenant]!!, stream.aggregate())
                stream.appendOne(BEvent())
                session.saveChanges()
                appended.merge(tenant, 1, Int::plus)
            }
        }
        assertEquals(4, theCache.hits)
        assertEquals(listOf("one", "two"), theCache.keys.map { it.tenantId() }.sorted())
    }

    @ParameterizedTest
    @EnumSource(FetchPath::class)
    fun an_archived_live_stream_is_not_served_from_the_cache(path: FetchPath) {
        configure(CachedPlan.LIVE)
        val streamId = startStream(3)
        warmUp(path, streamId, 3)
        archive(streamId)
        inSession { session ->
            val stream = fetch(session, path, streamId, 4)
            assertEquals(1, theCache.hits)
            assertNull(stream.aggregate())
            assertEquals(4L, stream.currentVersion())
        }
    }

    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun a_tombstoned_stream_is_not_served_from_the_cache_in_a_batch(plan: CachedPlan) {
        configure(plan)
        val streamId = startStream(3)
        warmUp(FetchPath.BATCHED, streamId, 3)
        theCache.store(theCache.singleKey(), tally(streamId, 100), theCache.singleEntry().version())
        tombstone(streamId)
        inSession { session ->
            val stream = fetch(session, FetchPath.BATCHED, streamId, 0)
            assertEquals(1, theCache.hits)
            assertEquals(0L, stream.currentVersion())
            // the snapshot stays where it was, and a fetch reads it as it does without the cache
            if (plan.inline) assertEquals(3, stream.aggregate()!!.aCount) else assertNull(stream.aggregate())
        }
    }

    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun fetch_many_from_the_cache_still_queues_the_up_front_lock(plan: CachedPlan) {
        configure(plan)
        val one = startStream(3)
        val two = startStream(2)
        warmUp(FetchPath.EXPECTED_VERSION, one, 3)
        warmUp(FetchPath.EXPECTED_VERSION, two, 2)
        inSession { session ->
            val streams = session.events.fetchManyForWriting(Bug6086Tally::class.java, listOf(two, one))
            assertEquals(2, theCache.hits)
            assertEquals(listOf(2, 3), streams.map { it.aggregate()!!.aCount })
            for (stream in streams) stream.appendOne(AEvent())
            sql.clear()
            session.saveChanges()
        }
        val save = sql.executedSql().trimStart()
        assertTrue(Regex("^select .*mt_streams.* for no key update").containsMatchIn(save.lineSequence().first().take(400)), save)
        assertEquals(1, Regex("for no key update").findAll(save).count())
    }
}

/**
 * What the cache takes off the wire, and what a session does with an instance that is in the cache: Marten's
 * `FetchForWriting/inline_cache_hit_query_counts.cs` and the cache's part of `Bug_6147_6148_fetch_plan_folds.cs`, by
 * name, and the JVM's own.
 */
class AggregateWriteCacheSessionBehaviorTests : AggregateWriteCacheContext("events_cache_sessions") {
    private fun simple(inline: Boolean, configure: (StoreOptions.Builder) -> Unit = {}) = cachedStore(SimpleAggregate::class.java, inline, configure)

    private fun readsOfTheAggregateTable(): Int = Regex("select [^;]*?mt_doc_simpleaggregate", RegexOption.IGNORE_CASE).findAll(sql.executedSql()).count()

    private fun roundTrip(cached: Boolean): SimpleAggregate {
        if (cached) simple(true) else storeOptions { options -> options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) } }
        val streamId = started(SimpleAggregate::class.java, AEvent(), BEvent())
        inSession { it.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(CEvent()); it.saveChanges() }
        inSession { session ->
            sql.clear()
            session.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(CEvent())
            session.saveChanges()
        }
        return store.querySession().use { query ->
            // counted before this load of the test's own
            loads = readsOfTheAggregateTable()
            query.load(SimpleAggregate::class.java, streamId)!!
        }
    }

    private var loads = -1

    @Test
    fun an_uncached_round_reads_the_snapshot_exactly_once() {
        val aggregate = roundTrip(cached = false)
        assertEquals(1, loads)
        assertEquals(listOf(1, 2, 4), listOf(aggregate.aCount, aggregate.cCount, aggregate.version))
    }

    /**
     * Marten's asserts that no statement of a round reads the snapshot's table. The JVM sends the load beside the
     * stream's version, with a condition that answers it with no row while the cached aggregate is current: one round
     * trip whatever the cache held, where Marten takes a second one for an entry that turns out to be behind.
     */
    @Test
    fun a_cache_hit_never_reads_the_snapshot_at_all() {
        val aggregate = roundTrip(cached = true)
        assertEquals(1, theCache.hits)
        assertEquals(1, loads)
        assertEquals(listOf(1, 2, 4), listOf(aggregate.aCount, aggregate.cCount, aggregate.version))
    }

    @Test
    fun the_stream_still_sees_the_events_it_appended() {
        simple(true)
        val streamId = started(SimpleAggregate::class.java, AEvent())
        inSession { it.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(BEvent()); it.saveChanges() }
        inSession { session ->
            val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(1, theCache.hits)
            assertNotNull(stream.aggregate())
            assertEquals(2L, stream.currentVersion())
            stream.appendOne(CEvent())
            session.saveChanges()
        }
        val reloaded = store.querySession().use { it.load(SimpleAggregate::class.java, streamId)!! }
        assertEquals(listOf(3, 1), listOf(reloaded.version, reloaded.cCount))
    }

    @ParameterizedTest
    @CsvSource("LIVE,false", "INLINE,false", "LIVE,true", "INLINE,true")
    fun reading_back_after_an_append_does_not_double_count_the_next_fetch_for_writing(plan: CachedPlan, projectLatest: Boolean) {
        // the store's own cache, as in Marten's
        storeOptions { options ->
            if (plan.inline) options.projections { it.snapshot(Bug6147Counter::class.java, SnapshotLifecycle.INLINE) }
            options.events { it.cacheAggregatesForWriting(Bug6147Counter::class.java) }
        }
        val id = started(Bug6147Counter::class.java, Bug6147Bumped())
        inSession { session ->
            session.events.fetchForWriting<Bug6147Counter>(id).appendOne(Bug6147Bumped())
            if (projectLatest) assertEquals(2, session.events.projectLatest<Bug6147Counter>(id)!!.count)
            else session.events.fetchLatest<Bug6147Counter>(id)
            session.saveChanges()
        }
        inSession { assertEquals(2, it.events.fetchForWriting<Bug6147Counter>(id).aggregate()!!.count) }
    }

    /**
     * `fetching_inline_aggregates_for_writing.fetch_for_writing_cache`: the cache it is named for is the session's
     * identity map. It runs here with the write cache off, as in Marten, and on.
     */
    @ParameterizedTest
    @CsvSource("false", "true")
    fun fetch_for_writing_cache(writeCache: Boolean) {
        storeOptions { options ->
            options.events {
                it.streamIdentity(StreamIdentity.AS_STRING).aggregateWriteCache(theCache)
                if (writeCache) it.cacheAggregatesForWriting(TestAggregate::class.java)
            }
            options.projections { it.add(TestProjection2(), ProjectionLifecycle.INLINE) }
            options.document(TestAggregate::class.java) { it.identity("streamKey") }
        }
        val streamKey = UUID.randomUUID().toString()
        inSession { session ->
            session.events.startStream(streamKey, NamedEvent2("foo"))
            session.saveChanges()

            var test = session.events.fetchForWriting<TestAggregate>(streamKey)
            assertEquals("foo", test.aggregate()!!.name)
            test.appendOne(NamedEvent2("bar"))
            session.saveChanges()

            test = session.events.fetchForWriting<TestAggregate>(streamKey)
            assertEquals("bar", test.aggregate()!!.name)
        }
        assertEquals(if (writeCache) 1 else 0, theCache.hits)
    }

    // =========== aggregate_write_cache_session.cs, on the live and the inline plan

    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun async_fetch_puts_nothing_in_the_cache_before_the_commit(plan: CachedPlan) {
        simple(plan.inline)
        val streamId = started(SimpleAggregate::class.java, AEvent(), BEvent())
        inSession { first ->
            inSession { second ->
                val one = first.events.fetchForWriting<SimpleAggregate>(streamId)
                assertTrue(theCache.keys.isEmpty())
                assertNotSame(one.aggregate(), second.events.fetchForWriting<SimpleAggregate>(streamId).aggregate())
            }
        }
        assertTrue(theCache.keys.isEmpty(), "a session that was closed saved nothing")
    }

    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun a_failed_commit_writes_nothing_back(plan: CachedPlan) {
        simple(plan.inline)
        val streamId = started(SimpleAggregate::class.java, AEvent(), BEvent())
        inSession { loser ->
            loser.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(CEvent())
            append(streamId, CEvent())
            assertThrows(EventStreamUnexpectedMaxEventIdException::class.java) { loser.saveChanges() }
            assertTrue(theCache.keys.isEmpty())

            loser.ejectAllPendingChanges()
            loser.store(BatchNeighbour())
            loser.saveChanges()
        }
        assertTrue(theCache.keys.isEmpty())
    }

    // =========== The JVM's own

    /** Marten 10.7.0 takes a second round trip for a single stream whose entry is of no use: a stale snapshot, one ahead, archived events. */
    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun a_fetch_is_one_round_trip_whatever_the_cache_held(plan: CachedPlan) {
        simple(plan.inline)
        val streamId = started(SimpleAggregate::class.java, AEvent(), AEvent())
        inSession { it.events.fetchForWriting<SimpleAggregate>(streamId); it.saveChanges() }
        val key = theCache.singleKey()
        for ((what, version) in listOf("current" to 2L, "behind" to 1L, "ahead" to 9L)) {
            theCache.store(key, someA(streamId, if (version == 1L) 1 else 2), version)
            inSession { session ->
                WireCounter().use { wire ->
                    val aggregate = session.events.fetchForWriting<SimpleAggregate>(streamId).aggregate()!!
                    assertEquals(1, wire.roundTrips(), "$what: " + wire.messages().joinToString("\n"))
                    assertEquals(2, aggregate.aCount, what)
                }
            }
            theCache.evict(key)
        }
    }

    /**
     * Another session takes the instance from the cache as soon as the save has committed. The first session has let go of
     * it by then: what it reads and saves afterwards does not touch the instance the other is deciding on.
     */
    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun a_session_lets_go_of_an_aggregate_once_it_is_cached(plan: CachedPlan) {
        simple(plan.inline)
        val streamId = started(SimpleAggregate::class.java, AEvent())
        store.identitySession().use { first ->
            first.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(AEvent())
            first.saveChanges()
            val shared = theCache.singleEntry().aggregate() as SimpleAggregate
            val counted = shared.aCount

            assertEquals(2, first.events.fetchLatest<SimpleAggregate>(streamId)!!.aCount)
            first.events.append(streamId, AEvent())
            first.saveChanges()
            first.events.projectLatest<SimpleAggregate>(streamId)
            assertEquals(counted, shared.aCount, "the first session applied an event to the cached instance")
        }
        inSession { next ->
            val stream = next.events.fetchForWriting<SimpleAggregate>(streamId)
            assertEquals(3L, stream.currentVersion())
            assertEquals(3, stream.aggregate()!!.aCount)
        }
    }

    @ParameterizedTest
    @CsvSource("LIVE,QUICK_WITH_SERVER_TIMESTAMPS", "INLINE,QUICK_WITH_SERVER_TIMESTAMPS", "LIVE,QUICK", "INLINE,QUICK")
    fun several_saves_of_one_session_each_go_on_from_the_cache(plan: CachedPlan, mode: EventAppendMode) {
        simple(plan.inline) { options -> options.events { it.appendMode(mode) } }
        val streamId = started(SimpleAggregate::class.java, AEvent())
        inSession { session ->
            for (round in 1..5) {
                val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
                assertEquals(round.toLong(), stream.currentVersion())
                assertEquals(round, stream.aggregate()!!.aCount)
                stream.appendOne(AEvent())
                session.saveChanges()
            }
        }
        assertEquals(4, theCache.hits)
    }

    /** At repeatable read a save with nothing to write leaves the transaction open: Marten's `HasSurvivingTransaction`. */
    @Test
    fun a_save_with_nothing_to_write_caches_nothing_while_its_transaction_is_open() {
        simple(false)
        val streamId = started(SimpleAggregate::class.java, AEvent())
        store.openSession(SessionOptions.builder().isolationLevel(IsolationLevel.REPEATABLE_READ).build()).use { session ->
            session.events.fetchForWriting<SimpleAggregate>(streamId)
            session.saveChanges()
            assertTrue(theCache.keys.isEmpty())

            session.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(AEvent())
            session.saveChanges()
            assertEquals(1L, theCache.singleEntry().version())
        }
    }

    /** Whether the caller commits is not known here, so its aggregates are dropped: a rolled-back one would be served. */
    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun a_save_in_a_callers_transaction_caches_nothing(plan: CachedPlan) {
        simple(plan.inline)
        val streamId = started(SimpleAggregate::class.java, AEvent())
        dataSource().connection.use { connection ->
            connection.autoCommit = false
            CommandPipeline.builder(store).build().execute(streamId, SessionHandler<UUID, Unit> { id, session ->
                session.events.fetchForWriting<SimpleAggregate>(id).appendOne(AEvent())
            }, CallerOwnedTransaction(connection))
            assertEquals(1, theCache.misses)
            assertTrue(theCache.keys.isEmpty())
            connection.rollback()
        }
        inSession { assertEquals(1, it.events.fetchForWriting<SimpleAggregate>(streamId).aggregate()!!.aCount) }
    }

    /** The other tenant's session shares the save, and its aggregate goes to the cache with it, under its own key. */
    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun a_nested_tenants_aggregate_is_cached_by_the_save_of_both(plan: CachedPlan) {
        simple(plan.inline) { options ->
            options.events { it.tenancyStyle(TenancyStyle.CONJOINED) }
            options.document(SimpleAggregate::class.java) { it.multiTenanted() }
        }
        val streamId = UUID.randomUUID()
        for ((tenant, count) in listOf("one" to 1, "two" to 4)) {
            store.lightweightSession(tenant).use { it.events.startStream(SimpleAggregate::class.java, streamId, *Array<Any>(count) { AEvent() }); it.saveChanges() }
        }
        store.lightweightSession("one").use { session ->
            session.events.fetchForWriting<SimpleAggregate>(streamId).appendOne(BEvent())
            session.forTenant("two").events.fetchForWriting<SimpleAggregate>(streamId).appendOne(CEvent())
            session.saveChanges()
        }
        assertEquals(setOf("one", "two"), theCache.keys.map { it.tenantId() }.toSet())
        for ((tenant, counts) in listOf("one" to listOf(1, 1, 0), "two" to listOf(4, 0, 1))) {
            store.lightweightSession(tenant).use { session ->
                val aggregate = session.events.fetchForWriting<SimpleAggregate>(streamId).aggregate()!!
                assertEquals(counts, listOf(aggregate.aCount, aggregate.bCount, aggregate.cCount), tenant)
            }
        }
        assertEquals(2, theCache.hits)
    }

    /** A stream started again under its id reaches the version of the aggregate cached before the store was emptied. */
    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun a_store_that_was_emptied_does_not_answer_from_before(plan: CachedPlan) {
        simple(plan.inline)
        val streamId = started(SimpleAggregate::class.java, AEvent(), AEvent())
        inSession { it.events.fetchForWriting<SimpleAggregate>(streamId); it.saveChanges() }
        assertEquals(1, theCache.keys.size)

        store.advanced.clean.deleteAllEventData()
        store.advanced.clean.deleteAllDocuments()
        inSession { it.events.startStream(SimpleAggregate::class.java, streamId, BEvent(), BEvent()); it.saveChanges() }
        inSession { session ->
            val aggregate = session.events.fetchForWriting<SimpleAggregate>(streamId).aggregate()!!
            assertEquals(listOf(0, 2), listOf(aggregate.aCount, aggregate.bCount))
        }
    }

    /** Two stores of one name handed one cache: neither answers from the other's aggregates. */
    @Test
    fun two_stores_with_one_cache_keep_their_aggregates_apart() {
        val first = simple(false)
        val streamId = started(SimpleAggregate::class.java, AEvent())
        inSession { it.events.fetchForWriting<SimpleAggregate>(streamId); it.saveChanges() }
        val second = separateStore { options -> options.events { it.aggregateWriteCache(theCache).cacheAggregatesForWriting(SimpleAggregate::class.java) } }
        assertEquals(first.storeName, second.storeName)
        second.lightweightSession().use { it.events.fetchForWriting<SimpleAggregate>(streamId); it.saveChanges() }
        assertEquals(0, theCache.hits)
        assertEquals(2, theCache.keys.size)
    }

    /** Eight writers on one stream through one cache, each trying until its event is in: nothing is lost or counted twice. */
    @ParameterizedTest
    @EnumSource(CachedPlan::class)
    fun writers_sharing_the_cache_never_fold_on_one_instance(plan: CachedPlan) {
        storeOptions { options ->
            if (plan.inline) options.projections { it.snapshot(SimpleAggregate::class.java, SnapshotLifecycle.INLINE) }
            options.events { it.cacheAggregatesForWriting(SimpleAggregate::class.java) }
        }
        val streamId = started(SimpleAggregate::class.java, AEvent())
        val start = CountDownLatch(1)
        Executors.newVirtualThreadPerTaskExecutor().use { threads ->
            val writers = (1..8).map {
                threads.submit {
                    start.await()
                    var written = 0
                    while (written < 10) {
                        try {
                            inSession { session ->
                                val stream = session.events.fetchForWriting<SimpleAggregate>(streamId)
                                val seen = stream.aggregate()!!.aCount.toLong()
                                stream.appendOne(AEvent())
                                session.saveChanges()
                                // only of a save that went through: an inline fetch reads the version and then the
                                // snapshot, and one written in between fails the save, cache or not
                                assertEquals(stream.startingVersion(), seen)
                            }
                            written++
                        } catch (_: ConcurrencyException) {
                            // another writer was first
                        }
                    }
                }
            }
            start.countDown()
            writers.forEach { it.get() }
        }
        inSession { assertEquals(81, it.events.fetchForWriting<SimpleAggregate>(streamId).aggregate()!!.aCount) }
        inSession { assertEquals(81, it.events.aggregateStream<SimpleAggregate>(streamId)!!.aCount) }
    }
}

/** JasperFx's `AggregateWriteCacheOptionsTests` and `EventRegistryAggregateCachingTests`, on the store's settings. No database. */
class AggregateWriteCacheOptionsTests {
    private fun events(configure: (net.jasperfx.marten.EventStoreOptions.Builder) -> Unit) =
        StoreOptions.builder(net.jasperfx.marten.testing.TestDataSource()).events { configure(it) }.build().events

    @Test
    fun caching_is_off_for_every_type_until_something_opts_in() {
        val options = events { }
        assertTrue(options.cachedAggregateTypes.isEmpty())
        assertNull(options.aggregateWriteCache)
        assertEquals(1000, options.aggregateWriteCacheSizeLimit)
    }

    @Test
    fun cache_aggregates_for_writing_enrolls_exactly_one_type() {
        val options = events { it.cacheAggregatesForWriting(SimpleAggregate::class.java).cacheAggregatesForWriting(SimpleAggregate::class.java) }
        assertEquals(setOf<Class<*>>(SimpleAggregate::class.java), options.cachedAggregateTypes)
    }

    @Test
    fun the_size_limit_argument_reaches_the_options() {
        // and a type that names no limit leaves it alone
        assertEquals(25, events {
            it.cacheAggregatesForWriting(SimpleAggregate::class.java, 25).cacheAggregatesForWriting(Bug6086Tally::class.java)
        }.aggregateWriteCacheSizeLimit)
    }

    @Test
    fun a_supplied_cache_wins_over_the_default() {
        val custom = RecentlyUsedAggregateWriteCache(3)
        assertSame(custom, events { it.aggregateWriteCache(custom).cacheAggregatesForWriting(SimpleAggregate::class.java) }.aggregateWriteCache)
    }

    @Test
    fun a_size_limit_with_no_room_for_an_entry_is_refused() {
        assertThrows(IllegalArgumentException::class.java) { events { it.cacheAggregatesForWriting(SimpleAggregate::class.java, 0) } }
        assertFalse(events { }.cachedAggregateTypes.contains(SimpleAggregate::class.java))
    }
}
