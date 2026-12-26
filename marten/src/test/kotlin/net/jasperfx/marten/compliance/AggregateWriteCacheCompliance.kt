package net.jasperfx.marten.compliance

import net.jasperfx.ConcurrencyException
import net.jasperfx.events.fetching.AggregateCacheKey
import net.jasperfx.events.fetching.AggregateWriteCache
import net.jasperfx.events.fetching.CachedAggregate
import net.jasperfx.events.fetching.RecentlyUsedAggregateWriteCache
import net.jasperfx.marten.compliance.fixture.ComplianceAggregateCacheFixture
import net.jasperfx.marten.compliance.fixture.EventStoreComplianceSuite
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

data class LedgerStarted(val owner: String)

data class AmountPosted(val amount: Int)

data class AmountReversed(val amount: Int)

class CachedLedger {
    var id: UUID = UUID(0L, 0L)
    var owner: String = ""
    var balance: Int = 0

    fun apply(e: AmountPosted) { balance += e.amount }
    fun apply(e: AmountReversed) { balance -= e.amount }

    companion object {
        @JvmStatic
        fun create(e: LedgerStarted): CachedLedger = CachedLedger().also { it.owner = e.owner }
    }
}

/** The control: the same shape and events, never opted in. */
class UncachedLedger {
    var id: UUID = UUID(0L, 0L)
    var owner: String = ""
    var balance: Int = 0

    fun apply(e: AmountPosted) { balance += e.amount }
    fun apply(e: AmountReversed) { balance -= e.amount }

    companion object {
        @JvmStatic
        fun create(e: LedgerStarted): UncachedLedger = UncachedLedger().also { it.owner = e.owner }
    }
}

class CachedJournal {
    var id: UUID = UUID(0L, 0L)
    var owner: String = ""
    var balance: Int = 0

    fun apply(e: AmountPosted) { balance += e.amount }
    fun apply(e: AmountReversed) { balance -= e.amount }

    companion object {
        @JvmStatic
        fun create(e: LedgerStarted): CachedJournal = CachedJournal().also { it.owner = e.owner }
    }
}

/** C#'s `RecordingAggregateWriteCache`: the real cache, with what was asked of it. */
internal class RecordingAggregateWriteCache : AggregateWriteCache {
    @Volatile
    private var inner = RecentlyUsedAggregateWriteCache()
    val storedKeys = CopyOnWriteArrayList<AggregateCacheKey>()
    val takenKeys = CopyOnWriteArrayList<AggregateCacheKey>()
    val hits: Long get() = inner.hits()

    override fun take(key: AggregateCacheKey): CachedAggregate? { takenKeys.add(key); return inner.take(key) }
    override fun store(key: AggregateCacheKey, aggregate: Any, version: Long) { storedKeys.add(key); inner.store(key, aggregate, version) }
    override fun storeIfNewer(key: AggregateCacheKey, aggregate: Any, version: Long): Boolean {
        storedKeys.add(key)
        return inner.storeIfNewer(key, aggregate, version)
    }
    override fun evict(key: AggregateCacheKey) = inner.evict(key)

    fun lastKeyFor(type: Class<*>): AggregateCacheKey? = storedKeys.lastOrNull { it.aggregateType() == type }
    fun wasStoredFor(type: Class<*>): Boolean = lastKeyFor(type) != null
    fun seed(key: AggregateCacheKey, aggregate: Any, version: Long) = inner.store(key, aggregate, version)
    fun reset() { inner = RecentlyUsedAggregateWriteCache(); storedKeys.clear(); takenKeys.clear() }
}

/**
 * The aggregate write cache behind `fetchForWriting`: JasperFx.Events.ComplianceTests'
 * `Suites/AggregateWriteCacheCompliance.cs` at JasperFx 3.35.0. Its three facts on an asynchronously kept snapshot
 * (`an_async_…`) wait for the daemon.
 */
class AggregateWriteCacheCompliance :
    EventStoreComplianceSuite<ComplianceAggregateCacheFixture>(ComplianceAggregateCacheFixture::class.java) {

    private val theCache: RecordingAggregateWriteCache get() = fixture.cache

    override fun beforeTest() {
        super.beforeTest()
        theCache.reset()
    }

    private fun anOpenVault(type: Class<*>, vararg events: Any): UUID {
        val streamId = UUID.randomUUID()
        openSession().use { session ->
            session.events.startStream(type, streamId, listOf<Any>(LedgerStarted("Hilda")) + events)
            session.saveChanges()
        }
        return streamId
    }

    private fun warm(type: Class<*>, streamId: UUID, amount: Int) = openSession().use { session ->
        session.events.fetchForWriting(type, streamId).appendOne(AmountPosted(amount))
        session.saveChanges()
    }

    /** By another node: the C# helper goes through a fetch as well. */
    private fun appendFromAnotherSession(type: Class<*>, streamId: UUID, amount: Int) = warm(type, streamId, amount)

    @Test
    fun the_cache_is_actually_consulted_when_a_type_opts_in() {
        val streamId = anOpenVault(CachedLedger::class.java, AmountPosted(100))
        warm(CachedLedger::class.java, streamId, 10)
        assertTrue(theCache.wasStoredFor(CachedLedger::class.java))

        val hitsBefore = theCache.hits
        warm(CachedLedger::class.java, streamId, 1)
        assertTrue(theCache.hits > hitsBefore)
    }

    @Test
    fun a_type_that_did_not_opt_in_is_never_cached() {
        val streamId = anOpenVault(UncachedLedger::class.java, AmountPosted(100))
        warm(UncachedLedger::class.java, streamId, 10)
        warm(UncachedLedger::class.java, streamId, 5)

        assertFalse(theCache.wasStoredFor(UncachedLedger::class.java))
        assertFalse(theCache.takenKeys.any { it.aggregateType() == UncachedLedger::class.java })
    }

    @Test
    fun the_stored_key_identifies_the_aggregate_it_came_from() {
        val streamId = anOpenVault(CachedLedger::class.java, AmountPosted(100))
        warm(CachedLedger::class.java, streamId, 10)

        val key = shouldNotBeNull(theCache.lastKeyFor(CachedLedger::class.java))
        assertEquals(CachedLedger::class.java, key.aggregateType())
        assertEquals(streamId, key.id())
        assertFalse(key.databaseIdentifier().isBlank())
        assertFalse(key.tenantId().isBlank())
    }

    @Test
    fun two_streams_of_the_same_type_get_their_own_entries() {
        val first = anOpenVault(CachedLedger::class.java, AmountPosted(100))
        val second = anOpenVault(CachedLedger::class.java, AmountPosted(7))
        warm(CachedLedger::class.java, first, 10)
        warm(CachedLedger::class.java, second, 1)

        val stream = openSession().events.fetchForWriting(CachedLedger::class.java, second)
        assertEquals(8, shouldNotBeNull(stream.aggregate()).balance)
    }

    @Test
    fun a_cache_hit_returns_the_state_a_cold_fetch_would_have() {
        val streamId = anOpenVault(CachedLedger::class.java, AmountPosted(100))
        warm(CachedLedger::class.java, streamId, 10)

        val stream = openSession().events.fetchForWriting(CachedLedger::class.java, streamId)
        val aggregate = shouldNotBeNull(stream.aggregate())
        assertEquals("Hilda", aggregate.owner)
        assertEquals(110, aggregate.balance)
        assertEquals(3L, stream.currentVersion())
        assertEquals(3L, stream.startingVersion())
    }

    @Test
    fun a_cached_baseline_still_sees_events_appended_by_someone_else() {
        val streamId = anOpenVault(CachedLedger::class.java, AmountPosted(100))
        warm(CachedLedger::class.java, streamId, 10)
        appendFromAnotherSession(CachedLedger::class.java, streamId, 25)

        val stream = openSession().events.fetchForWriting(CachedLedger::class.java, streamId)
        assertEquals(135, shouldNotBeNull(stream.aggregate()).balance)
        assertEquals(4L, stream.currentVersion())
    }

    @Test
    fun a_cached_baseline_ahead_of_the_stream_heals_itself() {
        val streamId = anOpenVault(CachedLedger::class.java, AmountPosted(100))
        warm(CachedLedger::class.java, streamId, 10)
        val key = shouldNotBeNull(theCache.lastKeyFor(CachedLedger::class.java))
        theCache.seed(key, CachedLedger().also { it.owner = "Hilda"; it.balance = 9999 }, 500)

        val stream = openSession().events.fetchForWriting(CachedLedger::class.java, streamId)
        assertEquals(110, shouldNotBeNull(stream.aggregate()).balance)
        assertEquals(3L, stream.currentVersion())
    }

    @Test
    fun an_evicted_entry_falls_back_to_a_correct_uncached_fetch() {
        val streamId = anOpenVault(CachedJournal::class.java, AmountPosted(100))
        warm(CachedJournal::class.java, streamId, 10)
        theCache.evict(shouldNotBeNull(theCache.lastKeyFor(CachedJournal::class.java)))

        val stream = openSession().events.fetchForWriting(CachedJournal::class.java, streamId)
        assertEquals(110, shouldNotBeNull(stream.aggregate()).balance)
        assertEquals(3L, stream.currentVersion())
    }

    @Test
    fun a_cached_baseline_cannot_suppress_a_concurrency_exception() {
        val streamId = anOpenVault(CachedLedger::class.java, AmountPosted(100))
        warm(CachedLedger::class.java, streamId, 10)
        val first = openSession()
        val second = openSession()
        val firstStream = first.events.fetchForWriting(CachedLedger::class.java, streamId, 3)
        val secondStream = second.events.fetchForWriting(CachedLedger::class.java, streamId, 3)

        firstStream.appendOne(AmountPosted(1))
        first.saveChanges()
        secondStream.appendOne(AmountPosted(2))
        assertThrows(ConcurrencyException::class.java) { second.saveChanges() }

        assertEquals(111, shouldNotBeNull(openSession().load(CachedLedger::class.java, streamId)).balance)
    }

    @Test
    fun a_stale_expected_version_still_fails_against_a_warm_cache() {
        val streamId = anOpenVault(CachedLedger::class.java, AmountPosted(100))
        warm(CachedLedger::class.java, streamId, 10)
        assertThrows(ConcurrencyException::class.java) {
            openSession().use { session ->
                session.events.fetchForWriting(CachedLedger::class.java, streamId, 99).appendOne(AmountPosted(1))
                session.saveChanges()
            }
        }
    }

    @Test
    fun a_failed_commit_leaves_no_poisoned_entry_behind() {
        val streamId = anOpenVault(CachedLedger::class.java, AmountPosted(100))
        warm(CachedLedger::class.java, streamId, 10)
        openSession().use { first ->
            openSession().use { second ->
                val firstStream = first.events.fetchForWriting(CachedLedger::class.java, streamId, 3)
                val secondStream = second.events.fetchForWriting(CachedLedger::class.java, streamId, 3)
                firstStream.appendOne(AmountPosted(1))
                first.saveChanges()
                secondStream.appendOne(AmountPosted(500))
                assertThrows(ConcurrencyException::class.java) { second.saveChanges() }
            }
        }

        val stream = openSession().events.fetchForWriting(CachedLedger::class.java, streamId)
        assertEquals(111, shouldNotBeNull(stream.aggregate()).balance)
        assertEquals(4L, stream.currentVersion())
    }
}
