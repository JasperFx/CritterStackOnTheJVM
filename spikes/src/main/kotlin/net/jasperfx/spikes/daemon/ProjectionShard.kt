package net.jasperfx.spikes.daemon

import net.jasperfx.AgentStatus
import net.jasperfx.blocks.Block
import net.jasperfx.events.Event
import net.jasperfx.events.daemon.DaemonSettings
import net.jasperfx.events.daemon.EventLoader
import net.jasperfx.events.daemon.EventRequest
import net.jasperfx.events.daemon.ProgressionProgressOutOfOrderException
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.sessions.SessionImpl
import net.jasperfx.projections.AsyncOptions
import net.jasperfx.projections.EventPage
import net.jasperfx.projections.ShardName
import net.jasperfx.weasel.BatchExecutor
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.Outcome
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.UnitOfWork
import java.time.Duration
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One asynchronous single-stream projection. Two threads at most: the owner, a virtual thread that loads pages, and
 * the one worker of a [Block], which applies and commits them in order.
 *
 * Everything a failure can spoil belongs to a [Run]. A run starts from the progression the database holds and has a
 * block of its own; any failure ends it, whatever it was, and the owner starts the next one from the database again.
 * So there is no failure whose outcome has to be known: a page whose `COMMIT` got no answer is either in the row the
 * next run reads or it is not.
 */
class ProjectionShard<T : Any>(
    private val store: DocumentStore,
    private val type: Class<T>,
    val name: ShardName,
    private val options: AsyncOptions,
    private val settings: DaemonSettings,
    private val highWater: HighWaterMark,
    private val leadership: Leadership = Leadership.SOLO,
    private val observer: StoreObserver = StoreObserver.NONE,
    loader: EventLoader? = null,
) : AutoCloseable {
    private val evolver = store.events.evolverFor(type)
    private val loader: EventLoader = loader ?: MartenEventLoader(store, evolver.handledEventTypes())
    private val progress = ProjectionProgress(store, name)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // guarded by the lock
    private var stopping = false
    private var owner: Thread? = null
    private var run: Run? = null

    @Volatile var status: AgentStatus = AgentStatus.STOPPED
        private set

    /** The last sequence known to be committed. */
    @Volatile var position = 0L
        private set

    /** Why the last run ended, or null. */
    @Volatile var lastFailure: Throwable? = null
        private set

    /** How many runs were started, and how many pages were committed. */
    @Volatile var runs = 0
        private set
    @Volatile var pages = 0L
        private set

    /** The most events that were ever loaded and not yet committed. */
    @Volatile var mostEventsHeld = 0
        private set

    fun start() = lock.withLock {
        if (owner?.isAlive == true) return@withLock
        stopping = false
        owner = Thread.ofVirtual().name("daemon-${name.identity()}").start(::own)
    }

    /**
     * Stops loading, and finishes what is loaded. True when all of it was committed within [timeout]; after that the
     * page in work is interrupted, which costs it its connection and rolls it back, and the rest is dropped.
     */
    fun stopAndDrain(timeout: Duration = settings.stopAndDrainTimeout()): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        val thread = signalStop() ?: return true
        // the owner notices at once, unless it is reading a page
        val ownerEnded = thread.join(left(deadline))
        if (!ownerEnded) { thread.interrupt(); thread.join() }
        val current = lock.withLock { run.also { run = null } }
        val drained = current == null || current.finish(left(deadline))
        status = AgentStatus.STOPPED
        return drained && ownerEnded
    }

    /** Stops at once. A page that is being written is interrupted, and its transaction rolled back. */
    fun stopNow() {
        val thread = signalStop() ?: return
        thread.interrupt()
        thread.join()
        lock.withLock { run.also { run = null } }?.abandon()
        status = AgentStatus.STOPPED
    }

    override fun close() { stopAndDrain() }

    private fun signalStop(): Thread? = lock.withLock {
        stopping = true
        changed.signalAll()
        owner.also { owner = null }
    }

    private fun left(deadline: Long): Duration = Duration.ofNanos(maxOf(0L, deadline - System.nanoTime()))

    // ---- the owner ----

    private fun own() {
        val subscription = highWater.onRise { lock.withLock { changed.signalAll() } }
        try {
            while (!lock.withLock { stopping }) {
                val current = try {
                    Run(progress.read())
                } catch (e: Exception) {
                    if (Thread.currentThread().isInterrupted) return
                    pauseAfter(e)
                    continue
                }
                position = current.floor
                lock.withLock { run = current }
                runs++
                status = AgentStatus.RUNNING
                val failure = current.load() ?: return // stopping: whoever stops the shard finishes the run
                lock.withLock { run = null }
                current.abandon()
                if (!leadership.holds()) { status = AgentStatus.STOPPED; lastFailure = failure; return }
                pauseAfter(failure)
            }
        } catch (_: InterruptedException) {
            // stopped
        } finally {
            subscription.close()
        }
    }

    /** Somebody else moved the row, or nobody knows whether we did: look again at once. Anything else waits. */
    private fun pauseAfter(failure: Throwable) {
        lastFailure = failure
        if (failure is ProgressionProgressOutOfOrderException || failure is UnknownCommit) return
        log.log(System.Logger.Level.DEBUG, "a run of the shard ended", failure)
        status = AgentStatus.PAUSED
        lock.withLock {
            var nanos = settings.agentPauseTime().toNanos()
            while (!stopping && nanos > 0) nanos = changed.awaitNanos(nanos)
        }
    }

    /** From one floor, read from the database, to the first failure. */
    private inner class Run(val floor: Long) {
        private val executor = BatchExecutor(store.ownedTransactions, store.writePolicy).also {
            it.observer = observer
            it.commandTimeoutMillis = store.options.commandTimeout.toMillis()
        }
        private val unitOfWork = UnitOfWork(cache = store.compositeCache)

        // guarded by the lock
        private var enqueued = floor
        private var committed = floor
        private var held = 0
        private var failure: Throwable? = null
        private var abandoned = false

        // Its capacity never holds the loader up: the hopper below does, and it counts sequences
        private val block = Block<EventPage>(1, Block.UNBOUNDED) { page -> work(page) }

        /** Loads until the shard is stopping (null) or the run has failed. */
        fun load(): Throwable? {
            while (true) {
                val ceiling = awaitWork() ?: return lock.withLock { failure }
                if (!leadership.holds()) return LostLeadership()
                val page = try {
                    loader.load(EventRequest().name(name).floor(enqueued).highWater(ceiling).batchSize(options.batchSize()))
                } catch (e: Exception) {
                    if (Thread.interrupted()) throw InterruptedException()
                    return e
                }
                lock.withLock {
                    if (stopping) return null
                    failure?.let { return it }
                    enqueued = page.ceiling()
                    held += page.size
                    if (held > mostEventsHeld) mostEventsHeld = held
                }
                block.post(page)
            }
        }

        /** The mark to read up to, once there is something to read and room for it; null when the run is over. */
        private fun awaitWork(): Long? {
            lock.withLock {
                while (true) {
                    if (stopping || failure != null) return null
                    val mark = highWater.current
                    // JasperFx's rule: sequences enqueued and not committed, against MaximumHopperSize
                    if (mark > enqueued && enqueued - committed < options.maximumHopperSize()) return mark
                    changed.await()
                }
            }
        }

        /** The block's one worker. A page after a failure is dropped: its floor was never committed. */
        private fun work(page: EventPage) {
            if (lock.withLock { failure } != null) return
            val outcome = try { commit(page); null } catch (e: Throwable) { e }
            lock.withLock {
                if (abandoned) return // a page of a run given up: the next one, if any, reads what became of it
                held -= page.size
                if (outcome == null) { committed = page.ceiling(); position = committed; pages++ } else failure = outcome
                changed.signalAll()
            }
            if (outcome is InterruptedException) Thread.currentThread().interrupt()
        }

        private fun commit(page: EventPage) {
            unitOfWork.reset()
            unitOfWork.add(progress.advance(page.floor(), page.ceiling()))
            if (page.isNotEmpty()) project(page)
            // the fence is the row; this only saves a page that cannot commit from being sent
            if (!leadership.holds()) throw LostLeadership()
            try {
                executor.execute(unitOfWork)
            } catch (e: Exception) {
                throw if (executor.lastOutcome == Outcome.Unknown && e !is ProgressionProgressOutOfOrderException) UnknownCommit(e) else e
            }
        }

        /** One slice per stream: its stored snapshot, the page's events applied, and the write at the stream's version. */
        private fun project(page: EventPage) {
            val storage = store.documents.storageFor(type)
            val mapping = store.documents.mappingFor(type)
            check(!storage.conjoined && mapping.idType == UUID::class.java) { "The spike stores documents with a UUID id and no tenant" }
            val guid = store.events.isGuid
            val tenants = LinkedHashMap<String, LinkedHashMap<Any, ArrayList<Event<*>>>>()
            for (envelope in page) {
                val event = envelope as Event<*>
                val id = storage.streamIdentityKey(if (guid) event.streamId() else event.streamKey())
                tenants.getOrPut(event.tenantId()) { LinkedHashMap() }.getOrPut(id) { ArrayList() }.add(event)
            }

            // every tenant's snapshots in one round trip
            val query = BatchedQuery(store.ownedTransactions, store.readPolicy, store.compositeCache)
            query.commandTimeoutMillis = store.options.commandTimeout.toMillis()
            val reads = tenants.map { (tenant, slices) ->
                val session = store.lightweightSession(tenant) as SessionImpl
                Triple(session, slices, query.add(storage.loadManyHandler(slices.keys, session)))
            }
            query.execute()

            for ((session, slices, read) in reads) session.use {
                val stored = HashMap<Any, T>()
                for (document in read.join().orEmpty()) stored[storage.identity(document)] = document
                for ((id, events) in slices) {
                    val before = stored[id]
                    var snapshot = before
                    for (event in events) snapshot = evolver.evolve(snapshot, id, session.projectionSession, event)
                    val version = events[events.size - 1].version()
                    if (snapshot != null) {
                        storage.setIdentity(snapshot, id)
                        storage.applyStreamVersion(snapshot, version)
                        unitOfWork.add(OverwriteProjected(mapping, store.serializer, id as UUID, snapshot, version))
                    } else if (before != null) {
                        unitOfWork.add(storage.delete(id, session))
                    }
                }
            }
        }

        /** Works off what is loaded. False when [timeout] passed first, and what was left is given up. */
        fun finish(timeout: Duration): Boolean {
            if (block.waitForCompletion(timeout)) return lock.withLock { failure } == null
            abandon()
            return false
        }

        fun abandon() {
            lock.withLock { abandoned = true }
            block.cancel()
        }
    }

    /** The answer to a page's `COMMIT` never came. */
    class UnknownCommit(cause: Throwable) : RuntimeException("It is not known whether a page was committed", cause)

    /** This process no longer holds the shard's lock. */
    class LostLeadership : RuntimeException("The shard's lock is no longer held")

    private companion object {
        val log: System.Logger = System.getLogger("net.jasperfx.spikes.daemon")
    }
}
