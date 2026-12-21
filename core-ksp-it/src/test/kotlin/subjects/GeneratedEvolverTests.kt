package subjects

import critterstack.projections.EventEnvelope
import critterstack.projections.Evolver
import critterstack.projections.Evolvers
import critterstack.projections.ProjectionSession
import critterstack.projections.suspendEvolverForProjection
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import subjects.java.Archived
import subjects.java.Credited
import subjects.java.Started
import subjects.java.JavaLedger
import java.util.UUID

/** Spike 3 Q1/Q2: evolvers the KSP processor generated in a real Gradle build, run against events. */
class GeneratedEvolverTests {
    private val id = UUID.randomUUID()

    private fun <S> run(ev: Evolver<S>, vararg events: Any): S? {
        var s: S? = null
        events.forEachIndexed { i, e -> s = ev.evolve(s, id, EventEnvelope.of(e, i + 1L, i + 1L, id)) }
        return s
    }

    @Test
    fun self_aggregating_immutable_with_companion_create_and_should_delete() {
        val ev = Evolvers.forAggregate(Account::class.java)
        assertEquals(Account(id, "ann", 7, 3), run(ev, Opened("ann"), Deposited(10), Withdrawn(3)))
        assertNull(run(ev, Opened("ann"), Closed))                    // balance 0: deleted
        assertNotNull(run(ev, Opened("ann"), Deposited(1), Closed))    // predicate false: kept
        assertEquals(setOf(Opened::class.java, Deposited::class.java, Withdrawn::class.java, Closed::class.java), ev.handledEventTypes())
    }

    @Test
    fun mutable_aggregate_built_by_its_no_arg_constructor_on_an_apply_only_first_event() {
        val t = run(Evolvers.forAggregate(Tally::class.java), Deposited(5), Withdrawn(2))!!
        assertEquals(2, t.count); assertEquals(3, t.total); assertEquals(id, t.id)
    }

    @Test
    fun projection_instance_methods_and_an_unconditional_delete() {
        val ev = Evolvers.forProjection<Summary>(SummaryProjection("Ms "))
        assertEquals(Summary("Ms ann", 2), run(ev, Opened("ann"), Deposited(1), Deposited(2)))
        assertNull(run(ev, Opened("ann"), Closed))
        assertTrue(Closed::class.java in ev.handledEventTypes())
    }

    @Test
    fun a_suspend_handler_with_a_session_makes_an_async_evolver() = runBlocking {
        val ev = suspendEvolverForProjection<Enriched>(EnrichedProjection())
        val session = object : ProjectionSession {
            @Suppress("UNCHECKED_CAST")
            override fun <T> load(type: Class<T>, id: Any): T = "!" as T
        }
        var s = ev.evolve(null, id, session, EventEnvelope.of(Opened("bo"), 1, 1, id))
        s = ev.evolve(s, id, session, EventEnvelope.of(Noted("hi"), 2, 2, id))
        assertEquals(Enriched(id, "bo", "hi!"), s)
    }

    @Test
    fun explicit_evolve_runs_after_an_inherited_apply_and_handles_the_sealed_leaves() {
        val ev = Evolvers.forAggregate(Workflow::class.java)
        val w = run(ev, Deposited(4), Opened("x"))!!
        assertEquals(listOf("base:4", "evolve:Deposited", "evolve:Opened"), w.log)
        assertEquals(setOf(Opened::class.java, Deposited::class.java, Withdrawn::class.java, Closed::class.java), ev.handledEventTypes())
    }

    @Test
    fun a_java_aggregate_with_nested_record_events_is_processed_too() {
        val l = run(Evolvers.forAggregate(subjects.java.NestedLedger::class.java), subjects.java.NestedEvents.Booked(3), subjects.java.NestedEvents.Booked(4))!!
        assertEquals(7, l.total)
    }

    @Test
    fun a_java_aggregate_is_processed_by_ksp_too() {
        val ev = Evolvers.forAggregate(JavaLedger::class.java)
        val l = run(ev, Started(100), Credited(5))!!
        assertEquals(105, l.balance); assertEquals(2, l.entries)
        assertNull(run(ev, Started(1), Archived()))
    }
}
