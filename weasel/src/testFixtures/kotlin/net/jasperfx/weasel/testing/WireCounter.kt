package net.jasperfx.weasel.testing

import net.jasperfx.weasel.*

import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * Counts pgJDBC protocol messages from its FINEST (TRACE) log: `FE=> Sync` is logged once per Sync sent
 * (QueryExecutorImpl.sendSync). Enable only around the measured call: FINEST logging is slow.
 */
class WireCounter(
    /** When set, only messages logged on this thread are counted (pgJDBC logs on the thread that sends). */
    private val onlyThread: Thread? = null,
    /** When set, messages logged on this thread are NOT counted (e.g. a test's own polling). */
    private val excludeThread: Thread? = null,
) : Handler(), AutoCloseable {
    val syncs = AtomicInteger()
    val parses = AtomicInteger()
    val binds = AtomicInteger()
    val executes = AtomicInteger()
    val namedParses = AtomicInteger()
    val binaryResultBinds = AtomicInteger()
    val lines = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val logger = Logger.getLogger("org.postgresql")
    private val oldLevel = logger.level

    init {
        level = Level.ALL
        logger.level = Level.FINEST
        logger.useParentHandlers = false
        logger.addHandler(this)
    }

    override fun publish(record: LogRecord) {
        if (onlyThread != null && Thread.currentThread() !== onlyThread) return
        if (excludeThread != null && Thread.currentThread() === excludeThread) return
        val raw = record.message ?: return
        val msg = try { if (record.parameters.isNullOrEmpty()) raw else java.text.MessageFormat.format(raw, *record.parameters) } catch (_: Exception) { raw }
        if (msg.contains("FE=>")) lines.add(msg.trim())
        when {
            msg.contains("FE=> Sync") -> syncs.incrementAndGet()
            msg.contains("FE=> Parse") -> { parses.incrementAndGet(); if (Regex("""stmt=S_\d+""").containsMatchIn(msg)) namedParses.incrementAndGet() }
            msg.contains("FE=> Bind") -> { binds.incrementAndGet() }
            msg.contains("FE=> Execute") -> executes.incrementAndGet()
        }
    }

    fun reset() { syncs.set(0); parses.set(0); binds.set(0); executes.set(0); namedParses.set(0); lines.clear() }

    override fun flush() {}
    override fun close() { logger.removeHandler(this); logger.level = oldLevel; logger.useParentHandlers = true }
}
