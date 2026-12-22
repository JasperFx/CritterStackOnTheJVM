package net.jasperfx.weasel.migrations

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Duration
import java.util.Locale
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * An in-process lock with a timeout and a message that says what to do about it (weasel#602): Weasel's `TimedLock`.
 * A semaphore rather than a monitor, so a virtual thread waiting on it never pins its carrier.
 */
class TimedLock {
    private val semaphore = Semaphore(1)

    /**
     * Take the lock within [timeout], or throw a [TimeoutException] naming [description] (what another thread is
     * busy doing). Close the returned releaser to let go.
     */
    @JvmOverloads
    fun lock(timeout: Duration, description: String? = null): AutoCloseable {
        if (semaphore.tryAcquire(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
            var released = false
            return AutoCloseable { if (!released) { released = true; semaphore.release() } }
        }
        val what = if (description.isNullOrEmpty()) "applying the schema" else description
        throw TimeoutException(
            "Timed out after ${seconds(timeout)}s waiting for another thread in this process to finish $what. " +
                "Apply migrations eagerly at startup (ApplyAllConfiguredChangesToDatabaseAsync or db-apply) so " +
                "runtime storage checks find them already applied.",
        )
    }

    private companion object {
        fun seconds(timeout: Duration): String =
            DecimalFormat("0.##", DecimalFormatSymbols.getInstance(Locale.ROOT)).format(timeout.toNanos() / 1_000_000_000.0)
    }
}
