package net.jasperfx.marten.storage

import net.jasperfx.internal.KeyLookup
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.HiloSequenceAdvanceToNextHiAttemptsExceededException
import net.jasperfx.marten.HiloSettings
import net.jasperfx.marten.StartupChecks
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.migrations.FeatureSchemaBase
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.tables.Table
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Marten's `SequenceFactory` as a feature (`hilo`): the `mt_hilo` table and the `mt_get_next_hi` function, in the
 * store's schema, with Marten 10.7's names, columns and source. A store has it only while one of its document types
 * has an `int` or `long` id (Marten's `StorageFeatures.SequenceIsRequired`), so a store without numeric ids has the
 * same objects as a .NET store without them.
 */
internal class HiloFeature(schema: Identifier, migrator: Migrator) : FeatureSchemaBase("hilo", migrator) {
    private val table = Table(DbObjectName(schema, Identifier.of(TABLE))).also {
        it.addColumn("entity_name", "varchar").asPrimaryKey()
        it.addColumn("hi_value", "bigint").defaultValue(0L)
    }
    private val function = SystemFunction.of(schema, FUNCTION, "varchar")

    override fun schemaObjects(): Iterable<SchemaObject> = listOf(table, function)

    companion object {
        const val TABLE = "mt_hilo"
        const val FUNCTION = "mt_get_next_hi"
    }
}

/**
 * The HiLo sequences of one store, by the name each is stored under: the sequence half of Marten's `SequenceFactory`.
 * A sequence is made the first time a document type with a numeric id is mapped and lives as long as the store.
 *
 * The name is Marten's (`SequenceFactory.GetSequenceName`): [HiloSettings.sequenceName] when the type's settings
 * name one, else the document class's simple name, which is what .NET's `Type.Name` is for the type of the same
 * name. Two document types with the same simple name, or the same sequence name, draw from one sequence, as in
 * Marten; the settings of the first one mapped are the sequence's.
 */
internal class HiloSequences(private val database: MartenDatabase) {
    // Written once per sequence name, when a type with a numeric id is first mapped; read by reset and close only (#27)
    private val sequences = KeyLookup<String, HiloIdSequence>()
    private val creation = Any()

    // The store's background threads: every prefetch in flight, whichever sequence started it and whether or not
    // that sequence still wants its block. Guarded by lifecycle, with closed, so that none starts behind a close.
    private val lifecycle = ReentrantLock()
    private val running = HashSet<Thread>()
    private var closed = false

    fun sequenceFor(mapping: DocumentMapping<*>): HiloIdSequence {
        val settings = mapping.hiloSettings ?: database.options.hiloSequenceDefaults
        val name = settings.sequenceName ?: mapping.documentType.simpleName
        return sequences.get(name) ?: synchronized(creation) {
            sequences.get(name) ?: HiloIdSequence(database, name, settings).also { sequences.put(name, it) }
        }
    }

    /** The sequence stored under [name], when a type that draws from it has been mapped. */
    fun find(name: String): HiloIdSequence? = sequences.get(name)

    /**
     * Forget every block held and every block prefetched: the next id of each sequence comes from a new
     * reservation. Called when the rows the blocks came from may be gone (Marten resets its sequences with its
     * schema checks, `ResetSchemaExistenceChecks`). A prefetch in flight is waited for first, so that none lands
     * after this returns.
     */
    fun reset() {
        for (sequence in sequences.values()) sequence.reset()
    }

    /** Wait for every prefetch in flight, each for at most the store's command timeout. Never throws. */
    fun awaitPrefetches() {
        for (sequence in sequences.values()) sequence.awaitPrefetch()
    }

    /**
     * Start a prefetch's thread, unless the store is closed. Started under the lock, so that a close sees every
     * thread either started and listed or not at all, and the thread cannot take itself off the list before it is on.
     */
    fun start(thread: Thread): Boolean = lifecycle.withLock {
        if (closed) return false
        thread.start()
        running.add(thread)
    }

    /** A prefetch's thread, as its last act. */
    fun unregister(thread: Thread) {
        lifecycle.withLock { running.remove(thread) }
    }

    /** How many prefetches are in flight. */
    fun prefetchesInFlight(): Int = lifecycle.withLock { running.size }

    /**
     * The store is closing. No prefetch starts from now on. The ones in flight are waited for, all together for at
     * most the store's command timeout, which is also the query timeout of a reservation, so a query that is stuck
     * has been cancelled by then. A prefetch still running after that is interrupted, which ends a wait for a
     * connection and closes the socket of one blocked on the network, and is waited for once more, for as long
     * again. So close() returns within twice the command timeout, and no thread and no connection of the store's
     * outlives it unless a thread ignored its interrupt for that long. Safe to call twice.
     */
    fun close() {
        val inFlight = lifecycle.withLock {
            closed = true
            running.toList()
        }
        if (join(inFlight)) return
        val stuck = inFlight.filter { it.isAlive }
        for (thread in stuck) thread.interrupt()
        join(stuck)
    }

    /** Wait for [threads], all together for at most the command timeout. False when one is still running. */
    private fun join(threads: List<Thread>): Boolean {
        val deadline = System.nanoTime() + database.options.commandTimeout.toNanos()
        try {
            for (thread in threads) thread.join(Duration.ofNanos((deadline - System.nanoTime()).coerceAtLeast(1L)))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return threads.none { it.isAlive }
    }
}

/**
 * One HiLo sequence: Marten's `HiloSequence` over Weasel's `HiloSequenceBase`, the synchronous path. An id is
 * `hi * maxLo + lo`: the `hi` is reserved with one call to `mt_get_next_hi`, and the block's [HiloSettings.maxLo] ids
 * are then issued from memory, `lo` going from 1 to `maxLo`. The first block of a new sequence is `hi` 0, so its ids
 * are 1 to `maxLo`.
 *
 * **Reservations are never part of a unit of work.** Each is one statement on a connection of its own from the
 * store's data source, which commits by itself. A save that fails, or a session that is closed without saving, does
 * not give its ids back: they are a gap, as in Marten.
 *
 * **Block prefetching** (marten#5862). Every time a block is installed, the next one is reserved in the background,
 * on a virtual thread of its own, the store's only background work. When the block held is used up, the prefetched
 * one is swapped in with no round trip. When there is none, it failed, or it has not arrived yet, the thread that
 * asked reserves a block itself, at once: it never waits for the prefetch (marten#5969). At most one prefetch is in
 * flight per sequence. A prefetch never fails anything: its failure is kept ([lastPrefetchFailure]), counted and
 * told to the store's observer, and the next block is reserved by the thread that needs it. Closing the store ends
 * the prefetches ([HiloSequences.close]).
 *
 * Consequences, as in Marten: a store reserves up to one block more than it uses, which is a gap when the process
 * ends; and when a caller's own reservation overtakes a prefetch still in flight, the prefetched block is the lower
 * one and is dropped, not issued behind the higher: ids from one sequence only increase, with a gap.
 *
 * **Retries.** As Marten: the function is asked again, up to [HiloSettings.maxAdvanceToNextHiAttempts] times, while
 * it answers a negative number, which only the function of an older Marten does.
 *
 * Thread-safe. [state] guards the block held and [prefetchLock] the prefetch slot; neither is held across I/O.
 * [advance] lets one thread install a block at a time, the others waiting for it. Marten's asynchronous path, and
 * the rules it needs for two advances that overlap, have no counterpart: every caller here is blocking.
 */
internal class HiloIdSequence(private val database: MartenDatabase, val entityName: String, val settings: HiloSettings) {
    private val state = ReentrantLock()
    private val advance = ReentrantLock()
    private val prefetchLock = ReentrantLock()
    private val maxLo: Long = settings.maxLo.toLong()
    private var currentHi = -1L
    private var currentLo = 1L

    // The one prefetch slot, read and replaced under prefetchLock. The future never fails: a failed prefetch is -1.
    private var prefetch: CompletableFuture<Long>? = null

    private val synchronousFetches = AtomicLong()
    private val prefetchedBlocks = AtomicLong()
    private val prefetchFailures = AtomicLong()
    private val discardedPrefetches = AtomicLong()
    private val startedPrefetches = AtomicLong()

    /** Blocks reserved by a thread that asked for an id: the first one, and each one whose prefetch had not arrived. */
    val synchronousFetchCount: Long get() = synchronousFetches.get()

    /** Blocks installed from a prefetch that had arrived, with no round trip. */
    val prefetchedBlockCount: Long get() = prefetchedBlocks.get()

    /** Prefetches that failed. Each only means that the next block was reserved by the thread that needed it. */
    val prefetchFailureCount: Long get() = prefetchFailures.get()

    /** Blocks a prefetch reserved that were dropped unused: overtaken by a caller's own, or below a new floor. */
    val discardedPrefetchCount: Long get() = discardedPrefetches.get()

    /** Prefetches started. */
    val prefetchesStarted: Long get() = startedPrefetches.get()

    /** What the last failed prefetch failed with. */
    @Volatile
    var lastPrefetchFailure: Throwable? = null
        private set

    private val schema = Identifier.of(database.options.databaseSchemaName)
    private val nextHiSql: String = SqlText().append("select ")
        .appendIdentifier(DbObjectName(schema, Identifier.of(HiloFeature.FUNCTION))).append("(?)").toString()
    private val floorSql: String = SqlText().append("update ")
        .appendIdentifier(DbObjectName(schema, Identifier.of(HiloFeature.TABLE)))
        .append(" set hi_value = ? where entity_name = ?").toString()

    /** The next id. Blocks for one round trip only when a block has to be reserved and none was prefetched. */
    fun nextLong(): Long {
        val issued = tryIssue()
        if (issued > 0) return issued
        advance.lock()
        try {
            while (true) {
                // Looked at again under the lock: another thread may have installed a block while this one waited
                val again = tryIssue()
                if (again > 0) return again
                advanceToNextHi()
            }
        } finally {
            advance.unlock()
        }
    }

    /**
     * Marten's `AdvanceToNextHiSync`: the prefetched block when it has arrived; otherwise, whether the prefetch is
     * still in flight, failed or was never started, a block of this thread's own, straight away.
     */
    private fun advanceToNextHi() {
        if (!tryInstallPrefetchedBlock()) {
            synchronousFetches.incrementAndGet()
            database.ensureStorage(HiloFeature::class.java)
            install(reserve())
        }
        startPrefetch()
    }

    /** The next id of the block held, or 0 when there is none left. Every id is at least 1. */
    private fun tryIssue(): Long {
        state.lock()
        try {
            if (currentHi < 0 || currentLo > maxLo) return 0L
            return currentHi * maxLo + currentLo++
        } finally {
            state.unlock()
        }
    }

    private fun install(hi: Long) {
        state.lock()
        try {
            currentHi = hi
            currentLo = 1L
        } finally {
            state.unlock()
        }
    }

    private fun tryInstallPrefetchedBlock(): Boolean {
        val hi = prefetchLock.withLock {
            val pending = prefetch
            if (pending == null || !pending.isDone) return false
            prefetch = null
            pending.getNow(-1L)
        }
        // The prefetch failed: it was counted and reported when it did
        if (hi < 0) return false
        state.lock()
        try {
            if (currentHi >= 0 && hi <= currentHi) {
                // A caller's own reservation overtook this prefetch and installed a later block. Handing this one
                // out now would issue ids behind ones already issued, so it is a gap instead.
                discardedPrefetches.incrementAndGet()
                return false
            }
            currentHi = hi
            currentLo = 1L
        } finally {
            state.unlock()
        }
        prefetchedBlocks.incrementAndGet()
        return true
    }

    private fun startPrefetch() {
        prefetchLock.withLock {
            if (prefetch != null) return
            val future = CompletableFuture<Long>()
            // A thread of its own: the reservation never runs on the caller's thread, which holds the advance lock,
            // and never inside a transaction the caller's thread is bound to
            val thread = Thread.ofVirtual().name(PREFETCH_THREAD_PREFIX + entityName).unstarted {
                var hi = -1L
                try {
                    hi = prefetchNextHi()
                } finally {
                    future.complete(hi)
                    database.sequences.unregister(Thread.currentThread())
                }
            }
            try {
                // Refused once the store is closed: none starts behind a close
                if (!database.sequences.start(thread)) return
            } catch (_: RuntimeException) {
                // No thread, no prefetch: the next block is reserved by the thread that needs it
                return
            }
            startedPrefetches.incrementAndGet()
            prefetch = future
        }
    }

    /** Reserve a block in the background. Never throws: a failure is -1, kept, counted and told to the observer. */
    private fun prefetchNextHi(): Long =
        try {
            reserve()
        } catch (e: Exception) {
            lastPrefetchFailure = e
            prefetchFailures.incrementAndGet()
            try {
                database.options.observer.sequencePrefetchFailed(entityName, e)
            } catch (_: Exception) {
                // An observer must never turn a handled failure into an unhandled one
            }
            -1L
        }

    private fun discardPrefetch() {
        val pending = prefetchLock.withLock { prefetch.also { prefetch = null } } ?: return
        // One still in flight ends by itself and is never read
        if (pending.isDone && pending.getNow(-1L) >= 0) discardedPrefetches.incrementAndGet()
    }

    /**
     * Wait for the prefetch in flight, if there is one, for at most the store's command timeout. Never throws. For
     * [reset], the store's close and tests.
     */
    fun awaitPrefetch() {
        val pending = prefetchLock.withLock { prefetch } ?: return
        try {
            pending.get(database.options.commandTimeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Left to end by itself
        } catch (_: ExecutionException) {
            // The future never fails
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Forget the block held and the block prefetched, so that the next id comes from a new reservation. A prefetch
     * in flight is waited for first: one that lands later would be a block of rows that may be gone.
     */
    fun reset() {
        advance.lock()
        try {
            awaitPrefetch()
            discardPrefetch()
            install(-1L)
        } finally {
            advance.unlock()
        }
    }

    /**
     * Marten's `SetFloor`: move the sequence's row so that every id issued from now on is above [floor], and hold a
     * block reserved above it. The row is set to `ceil(floor / maxLo)`, so the next block starts on the page after
     * the one [floor] is on. A block prefetched before the row moved is dropped. Another store, on this JVM or
     * elsewhere, goes on with the block it holds, and with the one it has prefetched, and sees the floor at its next
     * reservation.
     */
    fun setFloor(floor: Long) {
        require(floor >= 0) { "The floor of a HiLo sequence must not be negative" }
        val pages = floor / maxLo + if (floor % maxLo == 0L) 0 else 1
        advance.lock()
        try {
            // A block reserved ahead of the floor change would hand out ids below it. No prefetch starts while this
            // thread holds the advance lock, so once is enough
            discardPrefetch()
            database.ensureStorage(HiloFeature::class.java)
            val hi = database.createConnection().use { conn ->
                committing(conn) {
                    // The first reservation guarantees that the row exists
                    fetchNextHi(conn)
                    conn.prepareStatement(floorSql).use { ps -> // sql-gate: text written once by SqlText from the store's schema name and literals
                        ps.queryTimeout = StartupChecks.queryTimeoutSeconds(database.options)
                        ps.setLong(1, pages)
                        ps.setString(2, entityName)
                        ps.executeUpdate()
                    }
                    fetchNextHi(conn)
                }
            }
            install(hi)
            startPrefetch()
        } finally {
            advance.unlock()
        }
    }

    /** One reservation, on a connection of its own that commits by itself. */
    private fun reserve(): Long = database.createConnection().use { conn -> committing(conn) { fetchNextHi(conn) } }

    /** Marten's `FetchNextHiSync`: ask the function until it answers a `hi`. */
    private fun fetchNextHi(conn: Connection): Long {
        conn.prepareStatement(nextHiSql).use { ps -> // sql-gate: text written once by SqlText from the store's schema name and literals
            ps.queryTimeout = StartupChecks.queryTimeoutSeconds(database.options)
            ps.setString(1, entityName)
            for (attempt in 0 until settings.maxAdvanceToNextHiAttempts) {
                val hi = ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else -1L }
                if (hi >= 0) return hi
            }
        }
        throw HiloSequenceAdvanceToNextHiAttemptsExceededException()
    }

    /**
     * Run [work] with each statement committing by itself, whatever the pool hands out: a reservation left in an
     * open transaction would be rolled back when the connection goes back, and its `hi` given out a second time.
     */
    private inline fun <R> committing(conn: Connection, work: () -> R): R {
        val autoCommit = conn.autoCommit
        if (!autoCommit) conn.autoCommit = true
        try {
            return work()
        } finally {
            if (!autoCommit) {
                try {
                    conn.autoCommit = false
                } catch (_: java.sql.SQLException) {
                    // A broken connection is discarded by its pool; the failure being thrown is the one to report.
                }
            }
        }
    }

    companion object {
        /** The name of a prefetch's thread starts with this; the sequence's name follows. */
        const val PREFETCH_THREAD_PREFIX = "marten-hilo-prefetch-"
    }
}
