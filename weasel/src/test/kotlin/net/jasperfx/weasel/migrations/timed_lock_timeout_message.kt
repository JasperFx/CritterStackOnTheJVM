package net.jasperfx.weasel.migrations

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.TimeoutException

/** Weasel.Core.Tests `Migrations/timed_lock_timeout_message` (weasel#602). */
class timed_lock_timeout_message {
    @Test
    fun says_what_timed_out_and_what_to_do_about_it() {
        val theLock = TimedLock()
        theLock.lock(Duration.ofSeconds(1), "applying the schema for Documents").use {
            val ex = assertThrows<TimeoutException> {
                theLock.lock(Duration.ofMillis(50), "applying the schema for Documents")
            }
            for (expected in listOf("Timed out after 0.05s", "another thread in this process", "applying the schema for Documents",
                "ApplyAllConfiguredChangesToDatabaseAsync", "db-apply")) {
                assertTrue(ex.message!!.contains(expected), expected)
            }
        }
    }

    @Test
    fun still_reads_when_the_caller_names_nothing() {
        val theLock = TimedLock()
        theLock.lock(Duration.ofSeconds(1)).use {
            val ex = assertThrows<TimeoutException> { theLock.lock(Duration.ofMillis(50)) }
            assertTrue(ex.message!!.contains("finish applying the schema."))
        }
    }
}
