package net.jasperfx.marten.documents

import net.jasperfx.marten.HiloSettings
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.loadMany
import net.jasperfx.marten.nextId
import net.jasperfx.marten.storage.HiloIdSequence
import net.jasperfx.marten.test.OneOffConfigurationsContext
import net.jasperfx.marten.test.TestDatabase
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * A data source that can hold back or fail the connections a HiLo prefetch asks for, and no others: a prefetch runs
 * on a thread of its own whose name starts with [HiloIdSequence.PREFETCH_THREAD_PREFIX], so the thread that asks for
 * an id is never touched. It stands where Marten's tests override `FetchNextHiAsync`.
 */
private class PrefetchControl(private val inner: DataSource) : DataSource by inner {
    enum class Hold { NOTHING, BEFORE_THE_DATABASE, BEFORE_DELIVERY }

    @Volatile var hold: Hold = Hold.NOTHING
    @Volatile var fail: Boolean = false
    private val gate = CompletableFuture<Unit>()

    /** Completed once a prefetch held [Hold.BEFORE_DELIVERY] has reserved its block and committed it. */
    val reserved = CompletableFuture<Unit>()

    /** The threads that asked for a prefetch's connection. */
    val threads = ConcurrentLinkedQueue<Thread>()

    fun openGate() {
        gate.complete(Unit)
    }

    override fun getConnection(): Connection {
        val thread = Thread.currentThread()
        if (!thread.name.startsWith(HiloIdSequence.PREFETCH_THREAD_PREFIX)) return inner.connection
        threads.add(thread)
        if (fail) throw SQLException(FAILURE)
        if (hold == Hold.BEFORE_THE_DATABASE) {
            // Interruptible, as a wait for a pool's connection is
            try {
                gate.get()
            } catch (e: InterruptedException) {
                throw SQLException(INTERRUPTED, e)
            }
        }
        val conn = inner.connection
        if (hold != Hold.BEFORE_DELIVERY) return conn
        // The block is reserved and committed, and then held back from the sequence until the gate opens
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            try {
                val result = method.invoke(conn, *(args ?: emptyArray()))
                if (method.name == "close") {
                    reserved.complete(Unit)
                    gate.join()
                }
                result
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as Connection
    }

    companion object {
        const val FAILURE = "the prefetch cannot reach the database"
        const val INTERRUPTED = "interrupted while waiting for a connection"
    }
}

/** What the store's observer is told about its prefetches. */
private class PrefetchFailures : StoreObserver {
    val seen = ConcurrentLinkedQueue<Pair<String, Throwable>>()

    override fun sequencePrefetchFailed(sequenceName: String, failure: Throwable) {
        seen.add(sequenceName to failure)
    }
}

/**
 * The prefetch of HiLo blocks (#38): Marten's `hilo_prefetch_tests` (DocumentDbTests, Writing/Identity/Sequences)
 * under their names, and the JVM's own rule for closing a store.
 *
 * As in Marten's tests a sequence is made for the test under an entity name of its own, so the `hi` values are
 * exact. Where Marten's tests override the sequence's fetch, these hold back or fail the prefetch's connection
 * ([PrefetchControl]).
 *
 * Not ported: `the_async_path_waits_for_the_prefetch_instead_of_fetching_again` (the JVM has no asynchronous path:
 * every caller blocks), and `concurrent_sync_and_async_callers_never_get_the_same_id` is here for the one path there
 * is. Weasel's tests of two advances that overlap (`hilo_ids_only_increase_across_an_overlap`,
 * `hilo_set_floor_never_steps_back_tests`, `hilo_set_floor_race_tests`) test rules that exist because .NET's
 * synchronous and asynchronous advances run side by side; here one lock orders every advance and the floor.
 */
class HiloPrefetchTests : OneOffConfigurationsContext("documents_hilo_prefetch") {
    private val control = PrefetchControl(TestDatabase.current().dataSource())
    private val failures = PrefetchFailures()

    override fun dataSource(): DataSource = control

    /** A store with `mt_hilo` in its schema, and a sequence of this test's own in it. */
    private fun sequence(maxLo: Int, attempts: Int = HiloSettings.DEFAULT_MAX_ADVANCE_TO_NEXT_HI_ATTEMPTS): HiloIdSequence {
        storeOptions { it.registerDocumentType(Barrel::class.java).observer(failures) }
        return HiloIdSequence(store.database, "prefetch_" + UUID.randomUUID().toString().replace("-", ""),
            HiloSettings.builder().maxLo(maxLo).maxAdvanceToNextHiAttempts(attempts).build())
    }

    private fun ids(sequence: HiloIdSequence, count: Int): List<Long> = (1..count).map { sequence.nextLong() }

    private fun hiValue(entity: String): Long? = TestDataSource().connection.use { conn ->
        val sql = SqlText().append("select hi_value from ").appendIdentifier(DbObjectName(schemaName, "mt_hilo"))
            .append(" where entity_name = ?").toString()
        conn.prepareStatement(sql).use { ps -> // sql-gate: text written by SqlText from the test's schema name and literals
            ps.setString(1, entity)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
        }
    }

    // ---------------------------------------------------------------- Marten's hilo_prefetch_tests

    @Test
    fun the_prefetched_block_replaces_an_exhausted_one_without_a_synchronous_fetch() {
        val sequence = sequence(5)

        assertEquals(1L, sequence.nextLong())
        assertEquals(1, sequence.synchronousFetchCount, "the very first block has nothing to prefetch from")

        sequence.awaitPrefetch()
        assertEquals(0, sequence.prefetchFailureCount, "${sequence.lastPrefetchFailure}")

        // Crossing the block boundary at 6 used the prefetched block, so nothing was skipped
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), ids(sequence, 9))
        assertEquals(1, sequence.synchronousFetchCount)
        assertEquals(1, sequence.prefetchedBlockCount)
        assertEquals(0, sequence.prefetchFailureCount)
    }

    @Test
    fun falls_back_to_a_synchronous_fetch_when_the_prefetch_has_not_landed() {
        // A block size of 1 exhausts the block on every id, and the prefetch cannot reach the database until the gate
        // opens. Every id until then has to come from the synchronous fallback
        control.hold = PrefetchControl.Hold.BEFORE_THE_DATABASE
        val sequence = sequence(1)

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), ids(sequence, 5))
        assertEquals(5, sequence.synchronousFetchCount)
        assertEquals(0, sequence.prefetchedBlockCount)

        control.openGate()
        sequence.awaitPrefetch()

        // Only one prefetch is ever in flight, however many fallbacks ran meanwhile
        assertEquals(1, sequence.prefetchesStarted)

        // The prefetch reserved its hi after the five synchronous ones, so it is the next block
        assertEquals(6L, sequence.nextLong())
        assertEquals(5, sequence.synchronousFetchCount)
        assertEquals(1, sequence.prefetchedBlockCount)
    }

    @Test
    fun a_prefetch_overtaken_by_the_fallback_is_discarded_rather_than_issued_out_of_order() {
        // The prefetch reserves hi 1 straight away but is held back from delivering it, so the synchronous fallback
        // for the second id reserves hi 2
        control.hold = PrefetchControl.Hold.BEFORE_DELIVERY
        val sequence = sequence(1)

        assertEquals(1L, sequence.nextLong())
        control.reserved.get(10, TimeUnit.SECONDS)

        assertEquals(3L, sequence.nextLong())

        control.openGate()
        sequence.awaitPrefetch()

        // hi 1 arrived after hi 2 was installed, so handing it out now would go backwards: it is a gap
        assertEquals(4L, sequence.nextLong())
        assertEquals(1, sequence.discardedPrefetchCount)
        assertEquals(0, sequence.prefetchedBlockCount)
        assertEquals(3, sequence.synchronousFetchCount)
    }

    @Test
    fun the_synchronous_path_never_waits_on_a_prefetch_in_flight() {
        // marten#5969: a caller that needs a block reserves its own at once, whatever the prefetch is doing
        control.hold = PrefetchControl.Hold.BEFORE_THE_DATABASE
        val sequence = sequence(1)

        assertEquals(1L, sequence.nextLong())

        // The prefetch of the second block cannot reach the database until the gate opens
        val started = System.nanoTime()
        assertEquals(2L, sequence.nextLong())
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(1))

        assertEquals(2, sequence.synchronousFetchCount)
        assertEquals(0, sequence.prefetchedBlockCount)

        control.openGate()
        sequence.awaitPrefetch()

        // The prefetch reserved its hi after the fallback's, so it is simply the next block
        assertEquals(3L, sequence.nextLong())
        assertEquals(2, sequence.synchronousFetchCount)
        assertEquals(1, sequence.prefetchedBlockCount)
        assertEquals(0, sequence.discardedPrefetchCount)
    }

    @Test
    fun racing_a_prefetch_for_the_hilo_row_costs_the_synchronous_path_no_attempts() {
        // marten#5938, deterministically: another reservation has updated the mt_hilo row and not committed yet, as a
        // prefetch has while its round trip is in flight. A caller's own reservation then waits for the row. Under the
        // old compare-and-set function it came back with -1 once the other committed, and with a budget of one
        // attempt it failed. The atomic increment waits for the row and takes the block after the other's.
        // Here the other reservation is made by the test, on a connection it holds open.
        val sequence = sequence(1, attempts = 1)
        assertEquals(1L, sequence.nextLong())
        sequence.awaitPrefetch()

        val call = SqlText().append("select ").appendIdentifier(DbObjectName(schemaName, "mt_get_next_hi")).append("(?)").toString()
        val next = CompletableFuture<Long>()
        TestDataSource().connection.use { holder ->
            holder.autoCommit = false
            val held = holder.prepareStatement(call).use { ps -> // sql-gate: text written by SqlText from the test's schema name and literals
                ps.setString(1, sequence.entityName)
                ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
            }
            assertEquals(2L, held, "after hi 0, and hi 1 which the sequence has prefetched")

            // The prefetched block is used first, then a block is needed while the row is held
            assertEquals(2L, sequence.nextLong())
            Thread.ofVirtual().start {
                try {
                    next.complete(sequence.nextLong())
                } catch (e: Throwable) {
                    next.completeExceptionally(e)
                }
            }

            var sawTheRace = false
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            while (!next.isDone && System.nanoTime() < deadline) {
                if (fetchesWaitingOnTheHiloRow() >= 2) {
                    sawTheRace = true
                    break
                }
                Thread.sleep(10)
            }
            holder.commit()
            assertTrue(sawTheRace, "the caller's reservation and the prefetch never both queued behind the row lock")
        }

        // Two reservations were waiting for the row, the caller's own and the prefetch that followed the swap: they
        // took hi 3 and hi 4 in one order or the other, and neither came back without a block
        val id = next.get(10, TimeUnit.SECONDS)
        assertTrue(id == 4L || id == 5L, "the block after the one the test held: $id")
        sequence.awaitPrefetch()
        assertEquals(0, sequence.prefetchFailureCount, "${sequence.lastPrefetchFailure}")
        assertEquals(4L, hiValue(sequence.entityName))
    }

    private fun fetchesWaitingOnTheHiloRow(): Long = TestDataSource().connection.use { conn ->
        conn.prepareStatement("select count(*) from pg_stat_activity where datname = current_database() " +
            "and wait_event_type = 'Lock' and query like '%mt_get_next_hi%'").use { ps ->
            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    @Test
    fun a_failed_prefetch_falls_back_and_never_poisons_the_sequence() {
        control.fail = true
        val sequence = sequence(2)

        val ids = ArrayList<Long>()
        repeat(10) {
            ids.add(sequence.nextLong())
            sequence.awaitPrefetch()
        }

        assertEquals((1L..10L).toList(), ids)
        assertEquals(5, sequence.prefetchFailureCount)
        assertEquals(PrefetchControl.FAILURE, sequence.lastPrefetchFailure!!.message)
        assertEquals(0, sequence.prefetchedBlockCount)
        assertEquals(5, sequence.synchronousFetchCount)

        // The JVM's own: each failure was told to the store's observer, by the sequence's name, and thrown nowhere
        assertEquals(List(5) { sequence.entityName }, failures.seen.map { it.first })
        assertTrue(failures.seen.all { it.second.message == PrefetchControl.FAILURE })

        // Once the database is reachable again the prefetch takes over: the failed prefetch is swapped out for a
        // synchronous fetch, which starts a prefetch that now succeeds
        control.fail = false
        ids.add(sequence.nextLong())
        ids.add(sequence.nextLong())
        sequence.awaitPrefetch()
        ids.add(sequence.nextLong())

        assertEquals(listOf(11L, 12L, 13L), ids.drop(10))
        assertEquals(1, sequence.prefetchedBlockCount)
        assertEquals(5, failures.seen.size)
    }

    @Test
    fun resetting_the_floor_discards_a_block_reserved_below_it() {
        val sequence = sequence(5)

        assertEquals(1L, sequence.nextLong())
        sequence.awaitPrefetch() // hi 1 is now reserved and waiting
        assertEquals(0, sequence.prefetchFailureCount, "${sequence.lastPrefetchFailure}")

        sequence.setFloor(1000)
        assertEquals(1, sequence.discardedPrefetchCount)

        sequence.awaitPrefetch()
        val ids = ids(sequence, 12)

        assertTrue(ids.all { it > 1000 }, "$ids")
        assertEquals(ids.distinct().sorted(), ids)
    }

    /** Marten's `concurrent_sync_and_async_callers_never_get_the_same_id`, for the one path the JVM has. */
    @Test
    fun concurrent_callers_never_get_the_same_id() {
        val sequence = sequence(10)
        val drawn = ConcurrentLinkedQueue<List<Long>>()

        val threads = (1..8).map { Thread.ofVirtual().unstarted { drawn.add(ids(sequence, 250)) } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        val all = drawn.flatten()
        assertEquals(2000, all.size)
        assertEquals(2000, all.toSet().size, "no id twice")
        for (mine in drawn) assertEquals(mine.sorted(), mine, "the ids one caller is given only increase")
        assertEquals(0, sequence.prefetchFailureCount, "${sequence.lastPrefetchFailure}")
    }

    @Test
    fun concurrent_sessions_storing_documents_get_unique_ids() {
        storeOptions { it.hiloSequenceDefaults { h -> h.maxLo(10) }.registerDocumentType(Barrel::class.java) }
        store.storage.applyAllConfiguredChangesToDatabase()
        val stored = ConcurrentLinkedQueue<Long>()

        val threads = (1..8).map { n ->
            Thread.ofVirtual().unstarted {
                repeat(5) { round ->
                    val barrels = (1..5).map { Barrel(label = "t$n r$round") }
                    store.lightweightSession().use { it.store(barrels); it.saveChanges() }
                    stored.addAll(barrels.map { it.id })
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertEquals(200, stored.size)
        assertEquals(200, stored.toSet().size, "no id twice")
        assertEquals(200, store.querySession().use { it.loadMany<Barrel>(stored.toList()).size })
    }

    // ---------------------------------------------------------------- the JVM's own

    @Test
    fun a_prefetch_runs_on_a_virtual_thread_named_for_its_sequence() {
        storeOptions { it.registerDocumentType(Barrel::class.java) }
        assertEquals(1L, store.lightweightSession().use { it.nextId<Barrel>() })
        store.database.sequences.awaitPrefetches()

        assertEquals(listOf("marten-hilo-prefetch-Barrel" to true), control.threads.map { it.name to it.isVirtual })
        assertEquals(0, store.database.sequences.prefetchesInFlight())
        assertEquals(1L, hiValue("Barrel"), "hi 0 for the caller, hi 1 reserved ahead")
    }

    @Test
    fun no_id_at_or_below_the_floor_is_issued_once_the_floor_is_set() {
        val sequence = sequence(3)
        val floor = 5_000L
        val floorIsSet = AtomicBoolean()
        val below = ConcurrentLinkedQueue<Long>()
        val drawn = AtomicInteger()

        val threads = (1..4).map {
            Thread.ofVirtual().unstarted {
                repeat(300) {
                    val after = floorIsSet.get()
                    val id = sequence.nextLong()
                    drawn.incrementAndGet()
                    if (after && id <= floor) below.add(id)
                }
            }
        }
        threads.forEach { it.start() }
        while (drawn.get() < 100) Thread.onSpinWait()
        sequence.setFloor(floor)
        floorIsSet.set(true)
        threads.forEach { it.join() }

        assertEquals(emptyList<Long>(), below.toList(), "ids drawn after setFloor returned")
        assertTrue(sequence.nextLong() > floor)
    }

    @Test
    fun closing_the_store_waits_for_a_prefetch_in_flight_and_starts_no_other() {
        control.hold = PrefetchControl.Hold.BEFORE_THE_DATABASE
        storeOptions { it.hiloSequenceDefaults { h -> h.maxLo(2) }.registerDocumentType(Barrel::class.java) }
        val sequence = store.lightweightSession().use { session ->
            assertEquals(1L, session.nextId<Barrel>())
            store.database.sequences.find("Barrel")!!
        }
        assertEquals(1, sequence.prefetchesStarted)
        assertEquals(0L, hiValue("Barrel"), "the prefetch has not reached the database")

        Thread.ofVirtual().start {
            Thread.sleep(300)
            control.openGate()
        }
        val started = System.nanoTime()
        store.close()
        val waited = Duration.ofNanos(System.nanoTime() - started)

        assertTrue(waited >= Duration.ofMillis(250), "close() waited for the prefetch: $waited")
        assertEquals(1L, hiValue("Barrel"), "which had ended when close() returned")

        // A closed store's sessions go on working: the block prefetched before the close is used, and the block
        // after it is reserved by the thread that asks, with no prefetch behind it
        store.lightweightSession().use { session ->
            assertEquals(listOf(2L, 3L, 4L, 5L), (1..4).map { session.nextId<Barrel>() })
        }
        assertEquals(1, sequence.prefetchesStarted, "none after the close")
        assertEquals(1, sequence.prefetchedBlockCount)
        assertEquals(2, sequence.synchronousFetchCount)
        assertEquals(2L, hiValue("Barrel"))
        store.close()
    }

    @Test
    fun closing_the_store_interrupts_a_prefetch_that_outlasts_the_command_timeout() {
        // The prefetch waits for a connection it never gets, as it would on a pool with none to give
        control.hold = PrefetchControl.Hold.BEFORE_THE_DATABASE
        storeOptions { it.commandTimeout(Duration.ofSeconds(1)).registerDocumentType(Barrel::class.java).observer(failures) }
        assertEquals(1L, store.lightweightSession().use { it.nextId<Barrel>() })
        val sequence = store.database.sequences.find("Barrel")!!
        assertEquals(1, store.database.sequences.prefetchesInFlight())

        val started = System.nanoTime()
        store.close()
        val waited = Duration.ofNanos(System.nanoTime() - started)

        assertTrue(waited >= Duration.ofMillis(900) && waited < Duration.ofSeconds(2), "close() waited for the command timeout, then interrupted: $waited")
        assertEquals(0, store.database.sequences.prefetchesInFlight(), "no thread of the store's outlives the close")
        assertFalse(control.threads.single().isAlive)
        assertEquals(0L, hiValue("Barrel"), "and the prefetch reserved nothing")
        assertEquals(1, sequence.prefetchFailureCount)
        assertEquals(PrefetchControl.INTERRUPTED, failures.seen.single().second.message)

        // The closed store's sessions go on working, reserving on the calling thread
        assertEquals(1001L, store.lightweightSession().use { session -> (1..1000).map { session.nextId<Barrel>() }.last() })
        assertEquals(1, sequence.prefetchesStarted)
    }

    @Test
    fun closing_the_store_does_not_hang_on_a_reservation_stuck_behind_a_row_lock() {
        // A real stuck query: another transaction holds the sequence's row, and the prefetch waits for it on the wire
        storeOptions { it.commandTimeout(Duration.ofSeconds(1)).hiloSequenceDefaults { h -> h.maxLo(1) }.registerDocumentType(Barrel::class.java) }
        assertEquals(1L, store.lightweightSession().use { it.nextId<Barrel>() })
        val sequence = store.database.sequences.find("Barrel")!!
        sequence.awaitPrefetch()

        val call = SqlText().append("select ").appendIdentifier(DbObjectName(schemaName, "mt_get_next_hi")).append("(?)").toString()
        TestDataSource().connection.use { holder ->
            holder.autoCommit = false
            holder.prepareStatement(call).use { ps -> // sql-gate: text written by SqlText from the test's schema name and literals
                ps.setString(1, "Barrel")
                ps.executeQuery().use { rs -> rs.next() }
            }
            // The prefetched block is swapped in, and the prefetch behind it queues for the row
            assertEquals(2L, store.lightweightSession().use { it.nextId<Barrel>() })
            val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            while (fetchesWaitingOnTheHiloRow() < 1 && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(1, store.database.sequences.prefetchesInFlight())
            // The statement's own timer is the command timeout and started first: it is cancelled on the server
            // before the close has waited that long
            Thread.sleep(200)

            val started = System.nanoTime()
            store.close()
            val waited = Duration.ofNanos(System.nanoTime() - started)

            assertTrue(waited < Duration.ofSeconds(3), "close() is bounded by twice the command timeout: $waited")
            assertEquals(0, store.database.sequences.prefetchesInFlight(), "no thread of the store's outlives the close")
            assertEquals(0L, fetchesWaitingOnTheHiloRow(), "and none of its statements is still on the server")
            holder.rollback()
        }
        assertEquals(1, sequence.prefetchFailureCount)
        assertEquals(1L, hiValue("Barrel"), "the stuck reservation reserved nothing")
    }

    @Test
    fun a_burst_of_stores_at_block_boundaries_does_not_exhaust_a_small_pool() {
        // Two connections for twelve callers and the prefetch. A caller holds none while it draws an id, the
        // prefetch takes one and gives it back, and a reservation by a caller takes one for one round trip
        val pool = resources.add(Db.dataSource(maxPool = 2, extra = TestDataSource.WITH_SESSION_TIMEOUT, connectionTimeoutMs = 5_000))
        TestSchemas.drop(TestDataSource(), schemaName)
        val pooled = resources.add(StoreOptions.builder(pool).databaseSchemaName(schemaName)
            .hiloSequenceDefaults { h -> h.maxLo(3) }.registerDocumentType(Barrel::class.java).observer(failures).buildStore())
        pooled.storage.applyAllConfiguredChangesToDatabase()
        val stored = ConcurrentLinkedQueue<Long>()
        val refused = ConcurrentLinkedQueue<Throwable>()

        val threads = (1..12).map { n ->
            Thread.ofVirtual().unstarted {
                try {
                    repeat(10) { round ->
                        // four ids at blocks of three: every store crosses a block boundary
                        val barrels = (1..4).map { Barrel(label = "t$n r$round") }
                        pooled.lightweightSession().use { it.store(barrels); it.saveChanges() }
                        stored.addAll(barrels.map { it.id })
                    }
                } catch (e: Throwable) {
                    refused.add(e)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        pooled.database.sequences.awaitPrefetches()

        assertEquals(emptyList<Throwable>(), refused.toList(), "no caller timed out waiting for a connection")
        assertEquals(480, stored.size)
        assertEquals(480, stored.toSet().size, "no id twice")
        val sequence = pooled.database.sequences.find("Barrel")!!
        assertEquals(0, sequence.prefetchFailureCount, "${sequence.lastPrefetchFailure}")
        assertEquals(emptyList<Pair<String, Throwable>>(), failures.seen.toList())
        assertTrue(sequence.prefetchesStarted > 0)
        // Measured, not asserted: at blocks this small a block is used up before the prefetch behind it lands, so
        // most blocks are reserved by a caller and the prefetched ones are overtaken and dropped
        Results.line("hilo-prefetch", "- a pool of two connections, twelve callers storing four documents at a time at blocks of three (#38): " +
            "480 documents, no caller refused, no prefetch failed; ${sequence.synchronousFetchCount} blocks were reserved by a caller, " +
            "${sequence.prefetchedBlockCount} came from a prefetch, ${sequence.discardedPrefetchCount} prefetched blocks were overtaken and dropped, " +
            "of ${sequence.prefetchesStarted} prefetches started.")
        assertEquals(0, pooled.database.sequences.prefetchesInFlight())
        assertEquals(0, pool.hikariPoolMXBean.activeConnections, "every connection is back in the pool")
        assertTrue(pool.hikariPoolMXBean.totalConnections <= 2)
    }
}
