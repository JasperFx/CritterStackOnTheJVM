package net.jasperfx.critterstack.micrometer

import io.micrometer.common.KeyValues
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.GlobalObservationConvention
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.CommandKind.Command
import net.jasperfx.weasel.CommandKind.UnitOfWork
import net.jasperfx.weasel.Outcome
import net.jasperfx.weasel.Phase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException

/** The observer's callbacks in the orders the executors and the strategies make them. No database. */
class MicrometerStoreObserverTests {
    private val recorded = Recorded()
    private val observer = recorded.observer

    private fun owned(attempt: Int) { for (phase in listOf(Phase.Acquire, Phase.Begin, Phase.Execute)) observer.phaseStarted(phase, attempt) }
    private fun commit(kind: CommandKind, attempt: Int) {
        observer.phaseStarted(Phase.Commit, attempt)
        observer.phaseStarted(Phase.AfterCommit, attempt)
        observer.committed(kind, attempt, 1)
    }

    @Test
    fun a_command_that_commits_at_its_first_attempt() {
        observer.commandStarted(Command)
        owned(1)
        assertEquals(1, recorded.active())
        observer.flushed(Command, 1, 3)
        commit(Command, 1)

        assertEquals(mapOf("command/owned/committed/1/none" to 1L), recorded.commands())
        assertEquals(0, recorded.active())
        val context = recorded.stopped.single()
        assertEquals(3, context.operations)
        assertEquals(1, context.roundTrips)
        assertEquals("3", context.getHighCardinalityKeyValue("flush.operations")!!.value)
    }

    @Test
    fun a_command_re_run_after_a_conflict_is_one_observation_with_its_attempts() {
        observer.commandStarted(Command)
        owned(1)
        observer.attemptFailed(Command, 1, Outcome.Conflict, IllegalStateException())
        owned(2)
        observer.flushed(Command, 1, 1)
        commit(Command, 2)

        assertEquals(mapOf("command/owned/committed/2/none" to 1L), recorded.commands())
        val failed = recorded.meters.find("marten.command.attempt.failed").counters().single()
        assertEquals(1.0, failed.count())
        assertEquals("conflict", failed.id.getTag("command.outcome"))
        assertEquals("1", failed.id.getTag("command.attempts"))
    }

    @Test
    fun a_command_that_fails_for_good_has_its_outcome_and_its_exceptions_class() {
        observer.commandStarted(UnitOfWork)
        owned(1)
        val failure = SQLException("Key (id)=(secret) already exists", "23505")
        observer.attemptFailed(UnitOfWork, 1, Outcome.Deterministic, failure)
        observer.commandFailed(UnitOfWork, 1, Outcome.Deterministic, failure)

        assertEquals(mapOf("unit_of_work/owned/deterministic/1/SQLException" to 1L), recorded.commands())
        val error = recorded.stopped.single().error!!
        assertEquals("java.sql.SQLException (deterministic, SQLSTATE 23505)", error.message)
        assertNull(error.cause)
        assertEquals(failure.stackTrace.toList(), error.stackTrace.toList())
    }

    @Test
    fun a_failure_before_any_connection_was_asked_for_is_observed_too() {
        observer.commandStarted(Command)
        observer.attemptFailed(Command, 1, Outcome.NotStarted, IllegalStateException())
        observer.commandFailed(Command, 1, Outcome.NotStarted, IllegalStateException())

        assertEquals(mapOf("command/none/not_started/1/IllegalStateException" to 1L), recorded.commands())
    }

    @Test
    fun a_save_in_a_transaction_that_outlives_it_ends_with_its_flush() {
        observer.commandStarted(UnitOfWork)
        observer.phaseStarted(Phase.Execute, 1)
        observer.flushed(UnitOfWork, 2, 300)

        assertEquals(mapOf("unit_of_work/joined/flushed/1/none" to 1L), recorded.commands())
        observer.committed(UnitOfWork, 1, 1) // whenever the transaction's owner commits
        assertEquals(1, recorded.stopped.size)
    }

    @Test
    fun a_joined_command_is_not_observed_and_its_flush_is_counted() {
        observer.commandStarted(Command)
        observer.phaseStarted(Phase.Execute, 1)
        observer.flushed(Command, 1, 2)
        observer.committed(Command, 1, 1)

        assertTrue(recorded.started.isEmpty())
        val summary = recorded.meters.get(MicrometerStoreObserver.FLUSH_OPERATIONS).tag("command.kind", "command").summary()
        assertEquals(1, summary.count())
        assertEquals(2.0, summary.totalAmount())
    }

    @Test
    fun a_joined_command_inside_an_owned_one_leaves_the_outer_ones_observation_alone() {
        observer.commandStarted(Command)
        owned(1)
        // it writes nothing, so nothing says that it returned; then one that fails and is caught by the handler
        observer.commandStarted(Command)
        observer.phaseStarted(Phase.Execute, 1)
        observer.committed(Command, 1, 1)
        assertTrue(recorded.stopped.isEmpty())

        observer.commandStarted(Command)
        observer.phaseStarted(Phase.Execute, 1)
        observer.attemptFailed(Command, 1, Outcome.Deterministic, IllegalStateException())
        observer.commandFailed(Command, 1, Outcome.Deterministic, IllegalStateException())
        assertTrue(recorded.stopped.isEmpty())

        commit(Command, 1)
        assertEquals(mapOf("command/owned/committed/1/none" to 1L), recorded.commands())
        assertEquals(0, recorded.active())
    }

    @Test
    fun a_save_of_another_session_inside_a_command_is_an_observation_of_its_own() {
        observer.commandStarted(Command)
        owned(1)
        observer.commandStarted(UnitOfWork)
        owned(1)
        observer.flushed(UnitOfWork, 1, 1)
        commit(UnitOfWork, 1)
        observer.flushed(Command, 1, 5)
        commit(Command, 1)

        assertEquals(mapOf("command/owned/committed/1/none" to 1L, "unit_of_work/owned/committed/1/none" to 1L), recorded.commands())
        assertEquals(listOf(1, 5), recorded.stopped.map { it.operations })
    }

    @Test
    fun commands_on_different_threads_do_not_meet() {
        val threads = (1..50).map { i ->
            Thread.ofVirtual().start {
                observer.commandStarted(Command)
                owned(1)
                Thread.sleep(5)
                observer.flushed(Command, 1, i)
                commit(Command, 1)
            }
        }
        threads.forEach { it.join() }
        assertEquals(mapOf("command/owned/committed/1/none" to 50L), recorded.commands())
        assertEquals((1..50).toSet(), recorded.stopped.map { it.operations }.toSet())
    }

    @Test
    fun the_attempts_tag_has_an_end() {
        observer.commandStarted(Command)
        for (attempt in 1..40) {
            owned(attempt)
            observer.attemptFailed(Command, attempt, Outcome.Conflict, IllegalStateException())
        }
        observer.commandFailed(Command, 40, Outcome.Conflict, IllegalStateException())
        assertEquals(mapOf("command/owned/conflict/10+/IllegalStateException" to 1L), recorded.commands())
        assertEquals(10, recorded.meters.find("marten.command.attempt.failed").counters().size)
    }

    @Test
    fun a_store_is_a_tag_and_a_store_bound_twice_is_the_same_observer() {
        val billing = observer.forStore("Billing")
        billing.flushed(UnitOfWork, 1, 1)
        val summary = recorded.meters.get(MicrometerStoreObserver.FLUSH_OPERATIONS).tags("store.name", "Billing", "command.kind", "unit_of_work").summary()
        assertEquals(1, summary.count())
        assertSame(billing, billing.forStore("Billing"))
    }

    @Test
    fun the_failures_outside_a_command_are_counters() {
        observer.sequencePrefetchFailed("Order", IllegalStateException())
        observer.eventAppendFunctionReplaced("a", "b")
        observer.tombstoneWriteFailed(3, IllegalStateException())
        observer.eventSequencesUnfilled(4, "23505")
        fun count(name: String) = recorded.meters.get(name).counter().count()
        assertEquals(1.0, count(MicrometerStoreObserver.HILO_PREFETCH_FAILURES))
        assertEquals(1.0, count(MicrometerStoreObserver.APPEND_FUNCTION_REPLACED))
        assertEquals(3.0, count(MicrometerStoreObserver.TOMBSTONES_FAILED))
        assertEquals(4.0, count(MicrometerStoreObserver.SEQUENCES_UNFILLED))
    }

    @Test
    fun an_applications_own_convention_replaces_the_key_values() {
        recorded.observations.observationConfig().observationConvention(object : GlobalObservationConvention<StoreCommandContext> {
            override fun supportsContext(context: Observation.Context) = context is StoreCommandContext
            override fun getName() = "orders.store"
            override fun getLowCardinalityKeyValues(context: StoreCommandContext): KeyValues = KeyValues.of("kind", context.kind.name)
        })
        observer.commandStarted(Command)
        owned(1)
        observer.attemptFailed(Command, 1, Outcome.Conflict, IllegalStateException())
        owned(2)
        commit(Command, 2)
        assertEquals(listOf("error", "kind"), recorded.meters.get("orders.store").timer().id.tags.map { it.key })
        assertEquals(listOf("kind"), recorded.meters.get("orders.store.attempt.failed").counter().id.tags.map { it.key })
    }

    /** A command that started while nothing listened is never half observed. */
    @Test
    fun with_no_handler_nothing_is_kept_for_a_command() {
        val observations = ObservationRegistry.create()
        val quiet = MicrometerStoreObserver(observations, SimpleMeterRegistry())
        quiet.commandStarted(Command)
        observations.observationConfig().observationHandler(recorded.handler)
        quiet.phaseStarted(Phase.Acquire, 1)
        quiet.phaseStarted(Phase.AfterCommit, 1)
        quiet.committed(Command, 1, 1)
        assertTrue(recorded.started.isEmpty())

        quiet.commandStarted(Command)
        quiet.phaseStarted(Phase.Acquire, 1)
        assertEquals(1, recorded.started.size)
    }
}
