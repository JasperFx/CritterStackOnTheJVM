package net.jasperfx.projections

import kotlinx.coroutines.delay
import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * A [SuspendEvolver] as the [AsyncEvolver] a store runs (#46): the stage completes with what the suspend function
 * returns or throws, at once when it never suspends and later when it does.
 */
class SuspendEvolverTests {
    private class Counter(var count: Int = 0)

    private class Evolver(private val suspendFor: Long = 0, private val fail: Throwable? = null) : SuspendEvolver<Counter> {
        var sessionSeen: ProjectionSession? = null
        var idSeen: Any? = null

        override suspend fun evolve(snapshot: Counter?, id: Any?, session: ProjectionSession?, event: EventEnvelope<*>): Counter? {
            sessionSeen = session
            idSeen = id
            if (suspendFor > 0) delay(suspendFor)
            fail?.let { throw it }
            if (event.data() == "end") return null
            return (snapshot ?: Counter()).also { it.count++ }
        }

        override fun handledEventTypes(): Set<Class<*>> = setOf(String::class.java)
    }

    private val session = object : ProjectionSession {
        override fun <T : Any?> load(type: Class<T>, id: Any): T? = null
    }

    private fun event(data: String): EventEnvelope<*> = Event.of(data)

    @Test
    fun a_handler_that_never_suspends_has_completed_the_stage_when_the_call_returns() {
        val evolver = Evolver()
        val state = Counter(4)

        val stage = evolver.evolveAsync(state, "the id", session, event("one")).toCompletableFuture()

        assertTrue(stage.isDone)
        assertSame(state, stage.get())
        assertEquals(5, state.count)
        assertSame(session, evolver.sessionSeen)
        assertEquals("the id", evolver.idSeen)
    }

    @Test
    fun a_handler_that_suspends_completes_the_stage_later() {
        val stage = Evolver(suspendFor = 200).evolveAsync(null, null, session, event("one")).toCompletableFuture()

        assertFalse(stage.isDone)
        assertEquals(1, stage.get(5, TimeUnit.SECONDS)!!.count)
    }

    @Test
    fun a_null_from_the_handler_completes_the_stage_with_null() {
        val stage = Evolver().evolveAsync(Counter(1), null, session, event("end")).toCompletableFuture()

        assertTrue(stage.isDone)
        assertNull(stage.get())
    }

    @Test
    fun what_the_handler_throws_completes_the_stage_exceptionally_before_and_after_a_suspension() {
        val failure = IllegalStateException("not this event")

        val atOnce = Evolver(fail = failure).evolveAsync(null, null, session, event("one")).toCompletableFuture()
        assertTrue(atOnce.isCompletedExceptionally)
        assertSame(failure, assertThrows(ExecutionException::class.java) { atOnce.get() }.cause)

        val later = Evolver(suspendFor = 20, fail = failure).evolveAsync(null, null, session, event("one")).toCompletableFuture()
        assertSame(failure, assertThrows(ExecutionException::class.java) { later.get(5, TimeUnit.SECONDS) }.cause)
    }
}
