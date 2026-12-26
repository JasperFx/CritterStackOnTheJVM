package net.jasperfx.spikes

import com.lmax.disruptor.BlockingWaitStrategy
import com.lmax.disruptor.dsl.Disruptor
import com.lmax.disruptor.dsl.ProducerType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.launch
import net.jasperfx.blocks.Block
import org.jctools.queues.MpscBlockingConsumerArrayQueue
import reactor.core.publisher.Sinks
import reactor.core.scheduler.Schedulers
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.LinkedTransferQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/*
 * Issue #52: what a JVM counterpart of JasperFx's Block<T> could be built on. Each candidate is the least that hands
 * posted items to `workers` threads: a post and a worker loop, with no count, no error handling and no drain, so its
 * number is a lower bound for a block built on it. `Block` is what was built. BlockBenchmark.kt and BlockLatency.kt run them.
 */

/** JasperFx's Block<T>.DefaultBoundedCapacity. */
internal const val CAPACITY = 10_000

/** What a post hands over: the worker counts it off, and the publisher waits until all its items are done. */
class Work(private val items: Int) {
    private val remaining = AtomicInteger()
    @Volatile private var publisher: Thread? = null

    fun start() { publisher = Thread.currentThread(); remaining.set(items) }
    fun done() { if (remaining.decrementAndGet() == 0) LockSupport.unpark(publisher) }
    fun await() { while (remaining.get() > 0) LockSupport.park(this) }
}

interface Candidate<T> : AutoCloseable { fun post(item: T) }

internal fun <T : Any> candidate(name: String, workers: Int, action: (T) -> Unit): Candidate<T> = when (name) {
    "ArrayBlockingQueue" -> QueueCandidate(ArrayBlockingQueue(CAPACITY), workers, virtual = true, action)
    "ArrayBlockingQueue-platform" -> QueueCandidate(ArrayBlockingQueue(CAPACITY), workers, virtual = false, action)
    "LinkedBlockingQueue" -> QueueCandidate(LinkedBlockingQueue(CAPACITY), workers, virtual = true, action)
    "LinkedTransferQueue" -> QueueCandidate(LinkedTransferQueue(), workers, virtual = true, action)
    "lock" -> LockCandidate(CAPACITY, workers, action)
    "lock-on-demand" -> OnDemandCandidate(CAPACITY, workers, action)
    "ConcurrentLinkedQueue-park" -> ParkingCandidate(action).also { require(workers == 1) }
    "thread-per-item" -> ThreadPerItemCandidate(workers, action)
    "JCTools-mpsc" -> QueueCandidate(BlockingMpscQueue(), workers, virtual = true, action).also { require(workers == 1) }
    "Disruptor" -> DisruptorCandidate(action).also { require(workers == 1) }
    "coroutine-Channel" -> ChannelCandidate(workers, action)
    "Reactor" -> ReactorCandidate(action).also { require(workers == 1) }
    "Block" -> BlockCandidate(workers, action)
    else -> error("no candidate $name")
}

private fun startWorker(virtual: Boolean, body: Runnable): Thread =
    if (virtual) Thread.ofVirtual().start(body) else Thread.ofPlatform().daemon().start(body)

/** JCTools' queue lets its consumer wait and not its producers: `put` is unsupported, so a full queue is polled for room. */
private class BlockingMpscQueue<T : Any> : MpscBlockingConsumerArrayQueue<T>(CAPACITY) {
    override fun put(item: T) { while (!offer(item)) LockSupport.parkNanos(1_000) }
}

/** Any blocking queue: `put` waits for room when the queue is bounded, `take` waits for an item. */
private class QueueCandidate<T : Any>(private val queue: BlockingQueue<T>, workers: Int, virtual: Boolean, action: (T) -> Unit) : Candidate<T> {
    private val threads = List(workers) {
        startWorker(virtual) { try { while (true) action(queue.take()) } catch (_: InterruptedException) { } }
    }

    override fun post(item: T) = queue.put(item)
    override fun close() = threads.forEach { it.interrupt() }
}

/**
 * One lock over a growing ring, and a wake only when a worker is parked and no earlier wake is on its way to one: what
 * ArrayBlockingQueue does, with the state a block needs (its count, its latch) under the same lock.
 */
private class LockCandidate<T : Any>(private val capacity: Int, workers: Int, action: (T) -> Unit) : Candidate<T> {
    private val lock = ReentrantLock()
    private val items = lock.newCondition()
    private val room = lock.newCondition()
    private var ring = arrayOfNulls<Any>(16)
    private var head = 0
    private var size = 0
    private var parked = 0
    private var waitingWriters = 0

    private val threads = List(workers) {
        startWorker(virtual = true) { try { while (true) action(take()) } catch (_: InterruptedException) { } }
    }

    override fun post(item: T) = lock.withLock {
        while (size == capacity) { waitingWriters++; try { room.await() } finally { waitingWriters-- } }
        if (size == ring.size) grow()
        ring[(head + size) and (ring.size - 1)] = item
        size++
        if (parked > 0) { parked--; items.signal() }
    }

    @Suppress("UNCHECKED_CAST")
    private fun take(): T = lock.withLock {
        while (size == 0) { parked++; items.await() }
        val item = ring[head] as T
        ring[head] = null
        head = (head + 1) and (ring.size - 1)
        size--
        if (waitingWriters > 0) room.signal()
        item
    }

    private fun grow() {
        val next = arrayOfNulls<Any>(ring.size * 2)
        for (i in 0 until size) next[i] = ring[(head + i) and (ring.size - 1)]
        ring = next
        head = 0
    }

    override fun close() = threads.forEach { it.interrupt() }
}

/**
 * The same lock and ring with no worker that waits: a post starts a virtual thread when fewer than `workers` are running,
 * and a worker that finds nothing left ends. An idle block has no thread, so one nobody closed leaks none.
 */
private class OnDemandCandidate<T : Any>(private val capacity: Int, private val workers: Int, private val action: (T) -> Unit) : Candidate<T> {
    private val lock = ReentrantLock()
    private val room = lock.newCondition()
    private var ring = arrayOfNulls<Any>(16)
    private var head = 0
    private var size = 0
    private var running = 0
    private var waitingWriters = 0
    private val factory = Thread.ofVirtual().inheritInheritableThreadLocals(false).factory()
    private val worker = Runnable { while (true) action(take() ?: return@Runnable) }

    override fun post(item: T) {
        lock.lock()
        val start: Boolean
        try {
            while (size == capacity) { waitingWriters++; try { room.await() } finally { waitingWriters-- } }
            if (size == ring.size) grow()
            ring[(head + size) and (ring.size - 1)] = item
            size++
            start = running < workers
            if (start) running++
        } finally {
            lock.unlock()
        }
        if (start) factory.newThread(worker).start()
    }

    @Suppress("UNCHECKED_CAST")
    private fun take(): T? = lock.withLock {
        if (size == 0) { running--; return null }
        val item = ring[head] as T
        ring[head] = null
        head = (head + 1) and (ring.size - 1)
        size--
        if (waitingWriters > 0) room.signal()
        item
    }

    private fun grow() {
        val next = arrayOfNulls<Any>(ring.size * 2)
        for (i in 0 until size) next[i] = ring[(head + i) and (ring.size - 1)]
        ring = next
        head = 0
    }

    override fun close() = Unit
}

/** The JDK's lock-free queue and one worker that parks: a post wakes it only when it says it is parked. Unbounded. */
private class ParkingCandidate<T : Any>(action: (T) -> Unit) : Candidate<T> {
    private val queue = ConcurrentLinkedQueue<T>()
    @Volatile private var parked = false
    private val worker = startWorker(virtual = true) {
        while (!Thread.currentThread().isInterrupted) {
            val item = queue.poll()
            if (item != null) { action(item); continue }
            parked = true
            if (queue.isEmpty()) LockSupport.park(this)
            parked = false
        }
    }

    override fun post(item: T) { queue.offer(item); if (parked) LockSupport.unpark(worker) }
    override fun close() = worker.interrupt()
}

/** No worker at all: a virtual thread for each item, and a semaphore for how many run at once. The order is not kept. */
private class ThreadPerItemCandidate<T : Any>(workers: Int, private val action: (T) -> Unit) : Candidate<T> {
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val permits = Semaphore(workers)

    override fun post(item: T) {
        permits.acquire()
        executor.execute { try { action(item) } finally { permits.release() } }
    }
    override fun close() = executor.close()
}

private class DisruptorCandidate<T : Any>(action: (T) -> Unit) : Candidate<T> {
    private class Slot<T> { @JvmField var item: T? = null }

    private val disruptor = Disruptor({ Slot<T>() }, 16_384, Thread.ofPlatform().daemon().factory(), ProducerType.MULTI, BlockingWaitStrategy())
    private val ring = disruptor.apply { handleEventsWith({ slot: Slot<T>, _: Long, _: Boolean -> action(slot.item!!); slot.item = null }) }.start()

    override fun post(item: T) { val at = ring.next(); ring.get(at).item = item; ring.publish(at) }
    override fun close() = disruptor.halt()
}

/** kotlinx's Channel behind a blocking post, which is what a Java caller would get: workers are coroutines on Default. */
private class ChannelCandidate<T : Any>(workers: Int, action: (T) -> Unit) : Candidate<T> {
    val channel = Channel<T>(CAPACITY)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init { repeat(workers) { scope.launch { for (item in channel) action(item) } } }

    override fun post(item: T) { channel.trySendBlocking(item).getOrThrow() }
    override fun close() = scope.cancel()
}

/** For comparison only. An unbounded sink: Reactor's back pressure is asked for by the subscriber, not felt by a post. */
private class ReactorCandidate<T : Any>(action: (T) -> Unit) : Candidate<T> {
    private val sink = Sinks.many().unicast().onBackpressureBuffer<T>()
    private val scheduler = Schedulers.newSingle("reactor-candidate", true)
    private val lock = ReentrantLock() // a sink refuses concurrent emissions
    private val subscription = sink.asFlux().publishOn(scheduler).subscribe(action)

    override fun post(item: T) = lock.withLock { sink.tryEmitNext(item).orThrow() }
    override fun close() { subscription.dispose(); scheduler.dispose() }
}

/** Not a candidate but the outcome: jasperfx's own Block, with its count, its error handling and its drain. */
private class BlockCandidate<T : Any>(workers: Int, action: (T) -> Unit) : Candidate<T> {
    private val block = Block<T>(workers, action)

    override fun post(item: T) = block.post(item)
    override fun close() = block.close()
}
