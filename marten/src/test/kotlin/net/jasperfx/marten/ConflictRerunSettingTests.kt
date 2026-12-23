package net.jasperfx.marten

import net.jasperfx.marten.testing.SpikeStore
import net.jasperfx.marten.testing.Accounts
import net.jasperfx.marten.testing.NoDatabase
import net.jasperfx.weasel.ConcurrencyException
import net.jasperfx.weasel.ConcurrentUpdateException
import net.jasperfx.weasel.EventStreamUnexpectedMaxEventIdException
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * The store's conflict re-run setting (#32) on the command pipeline: on by default, a version conflict re-runs the
 * handler from a fresh read; off, the conflict fails the command on its first attempt.
 *
 * The conflict is made on purpose: right before the first attempt's append, another command appends to the same stream.
 */
class ConflictRerunSettingTests {
    companion object {
        @JvmStatic @BeforeAll fun schema() { SpikeStore.reset() }
    }

    private fun resilience(configure: (ResilienceOptions.Builder) -> Unit = {}): ResilienceOptions =
        StoreOptions.builder(NoDatabase).resilience(configure).build().resilience

    private fun isConflict(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            if (t is EventStreamUnexpectedMaxEventIdException || t is ConcurrentUpdateException || t is ConcurrencyException) return true
            if (t is org.postgresql.util.PSQLException && (t.sqlState == "40001" || t.sqlState == "MT003")) return true
            t = t.cause
        }
        return false
    }

    /** A pipeline whose first attempt of the next command loses a race for the stream. */
    private fun contended(ds: javax.sql.DataSource, options: PipelineOptions, stream: UUID): CommandPipeline {
        val other = SpikeStore.pipeline(ds)
        val pipeline = SpikeStore.pipeline(ds, options)
        pipeline.beforeAppend = CommandPipeline.AttemptHook { attempt, _ -> if (attempt == 1) other.handle(Accounts, Accounts.Deposit(stream, 1000)) }
        return pipeline
    }

    @Test
    fun by_default_a_version_conflict_reruns_the_handler() {
        Db.dataSource(maxPool = 4).use { ds ->
            val stream = UUID.randomUUID().also { SpikeStore.pipeline(ds).handle(Accounts, Accounts.Open(it)) }
            val pipeline = contended(ds, resilience().pipelineOptions(), stream)

            val result = pipeline.handle(Accounts, Accounts.Deposit(stream, 5))

            assertEquals(2, result.attempts, "the second attempt read the other command's event and appended after it")
            assertEquals(1005, Accounts.persisted(stream).snapshotBalance)
        }
    }

    @Test
    fun with_conflict_reruns_off_the_conflict_fails_the_command_on_its_first_attempt() {
        Db.dataSource(maxPool = 4).use { ds ->
            val stream = UUID.randomUUID().also { SpikeStore.pipeline(ds).handle(Accounts, Accounts.Open(it)) }
            val pipeline = contended(ds, resilience { it.conflictRerunEnabled(false) }.pipelineOptions(), stream)

            val failure = assertThrows(Throwable::class.java) { pipeline.handle(Accounts, Accounts.Deposit(stream, 5)) }

            assertTrue(isConflict(failure), failure.toString())
            assertEquals(1000, Accounts.persisted(stream).snapshotBalance, "only the other command's deposit is there")
            assertEquals(2, Accounts.persisted(stream).events)
        }
    }
}
