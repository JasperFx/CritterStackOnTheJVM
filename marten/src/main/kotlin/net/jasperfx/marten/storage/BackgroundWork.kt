package net.jasperfx.marten.storage

import net.jasperfx.marten.StoreOptions
import java.time.Duration
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The background threads of one store: every prefetch of a HiLo block in flight (#38) and every write of a failed
 * save's tombstones in flight (#43), whatever started it. One per store, so that the store has one close and one
 * deadline for all of its background work, and nothing here is static.
 *
 * Guarded by one lock, with [closed], so that a close sees every thread either started and listed or not at all,
 * and none starts behind a close.
 */
internal class BackgroundWork(private val options: StoreOptions) {
    private val lifecycle = ReentrantLock()
    private val running = HashSet<Thread>()
    private var closed = false

    /**
     * Start [thread], unless the store is closed. Started under the lock, so that the thread cannot take itself off
     * the list before it is on. The thread calls [unregister] as its last act.
     */
    fun start(thread: Thread): Boolean = lifecycle.withLock {
        if (closed) return false
        thread.start()
        running.add(thread)
    }

    /** A background thread, as its last act. */
    fun unregister(thread: Thread) {
        lifecycle.withLock { running.remove(thread) }
    }

    /** How many threads whose name starts with [namePrefix] are in flight. */
    fun inFlight(namePrefix: String): Int = lifecycle.withLock { running.count { it.name.startsWith(namePrefix) } }

    /**
     * Wait for the threads in flight whose name starts with [namePrefix], all together for at most the store's
     * command timeout. Never throws; false when one is still running. The store stays open: a thread started
     * after this was called is not waited for.
     */
    fun await(namePrefix: String): Boolean = join(lifecycle.withLock { running.filter { it.name.startsWith(namePrefix) } })

    /**
     * The store is closing. No background thread starts from now on. The ones in flight are waited for, all
     * together for at most the store's command timeout, which is also the query timeout of what they send, so a
     * query that is stuck has been cancelled by then. One still running after that is interrupted, which ends a
     * wait for a connection or a pause and closes the socket of one blocked on the network, and is waited for once
     * more, for as long again. So this returns within twice the command timeout, and no thread and no connection
     * of the store's outlives it unless a thread ignored its interrupt for that long. Safe to call twice.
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
        val deadline = System.nanoTime() + options.commandTimeout.toNanos()
        try {
            for (thread in threads) thread.join(Duration.ofNanos((deadline - System.nanoTime()).coerceAtLeast(1L)))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return threads.none { it.isAlive }
    }
}
