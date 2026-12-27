package net.jasperfx.spikes.daemon

import net.jasperfx.events.daemon.DaemonSettings
import net.jasperfx.events.daemon.highwater.HighWaterDetector
import net.jasperfx.events.daemon.highwater.HighWaterStatistics
import net.jasperfx.events.daemon.highwater.HighWaterStatus
import java.time.Duration

/**
 * JasperFx's `HighWaterAgent`: polls a detector and raises the mark. One virtual thread.
 *
 * .NET's watchdog restarts a loop that hangs and leaves the old one behind, because a hung task cannot be ended. A
 * thread can: [restartIfStalled] interrupts it, which closes the socket it reads from, and waits for it to end. So
 * there is never a second loop, and no generation counter.
 */
class HighWaterAgent(
    private val detector: HighWaterDetector,
    private val settings: DaemonSettings,
    private val mark: HighWaterMark,
    private val name: String = "daemon-high-water",
) : AutoCloseable {
    private var thread: Thread? = null
    @Volatile private var lastPoll = 0L

    @Volatile var lastFailure: Throwable? = null
        private set

    /** How often [restartIfStalled] had to act. */
    @Volatile var restarts = 0
        private set

    @Synchronized fun start() {
        if (thread?.isAlive == true) return
        lastPoll = System.nanoTime()
        thread = Thread.ofVirtual().name(name).start(::poll)
    }

    @Synchronized override fun close() {
        thread?.let { it.interrupt(); it.join() }
        thread = null
    }

    /** For the owner to call on its own cadence: a loop that ended or has not finished a poll for [limit] is started again. */
    @Synchronized fun restartIfStalled(limit: Duration = settings.highWaterStalenessThreshold()): Boolean {
        val running = thread ?: return false
        if (running.isAlive && System.nanoTime() - lastPoll < limit.toNanos()) return false
        restarts++
        close()
        start()
        return true
    }

    private fun poll() {
        try {
            var previous: HighWaterStatistics? = null
            while (true) {
                var pause = settings.slowPollingTime()
                try {
                    val statistics = detector.detect()
                    val before = previous ?: statistics
                    // the first reading has nothing to be compared with: it is published, and the next one is judged
                    val status = if (previous == null) HighWaterStatus.CHANGED else statistics.interpretStatus(before)
                    if (status == HighWaterStatus.STALE) {
                        // `before` is the last reading that was not stale, so this is how long the mark has stood
                        if (Duration.between(before.timestamp(), statistics.timestamp()) >= settings.staleSequenceThreshold()) {
                            val safe = detector.detectInSafeZone()
                            mark.raise(safe.currentMark())
                            previous = safe
                            pause = settings.fastPollingTime()
                        }
                    } else {
                        mark.raise(statistics.currentMark())
                        previous = statistics
                        if (status == HighWaterStatus.CHANGED) pause = settings.fastPollingTime()
                    }
                    lastFailure = null
                } catch (e: Exception) {
                    if (Thread.currentThread().isInterrupted) return
                    lastFailure = e
                    log.log(System.Logger.Level.DEBUG, "the high-water mark could not be read", e)
                }
                lastPoll = System.nanoTime()
                Thread.sleep(pause)
            }
        } catch (_: InterruptedException) {
            // closed, or restarted
        }
    }

    private companion object {
        val log: System.Logger = System.getLogger("net.jasperfx.spikes.daemon")
    }
}
