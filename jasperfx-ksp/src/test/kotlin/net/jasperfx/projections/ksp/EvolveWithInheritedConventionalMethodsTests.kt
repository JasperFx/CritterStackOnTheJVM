package net.jasperfx.projections.ksp

import net.jasperfx.events.EventEnvelope

import net.jasperfx.projections.ksp.Harness.kotlin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of EvolveWithInheritedConventionalMethodsTests (#1241). The .NET generator learns an explicit Evolve's event
 * set by scanning its body; on the JVM it is declared (@Handles, or a sealed parameter type), and an undeclared evolve
 * is a catch-all. The routing is unchanged: an inherited conventional handler takes its event first, then evolve runs
 * too when it also takes that type (or is a catch-all); methods the type declares itself are left to evolve.
 */
class EvolveWithInheritedConventionalMethodsTests {
    private fun fixture(sub: String) = kotlin("""
        package t
        import net.jasperfx.projections.*
        import net.jasperfx.events.*
        import java.util.UUID
        data class BaseHandled(val n: Int)
        data class BaseAsyncHandled(val n: Int)
        interface ISharedMarker
        data class Shared(val n: Int) : ISharedMarker
        data class Own(val n: Int)
        data class Removed(val n: Int)
        abstract class WorkflowBase {
            val log = ArrayList<String>()
            fun apply(e: BaseHandled) { log += "apply:BaseHandled" }
            fun apply(e: Shared) { log += "apply:Shared" }
        }
        $sub
    """)

    private fun run(sub: String, scenario: String): Harness.Result =
        Harness.run(fixture(sub + "\n" + scenario))

    @Test
    fun inherited_apply_methods_are_dispatched_ahead_of_a_mutable_object_evolve() {
        val r = run("""
            class Workflow : WorkflowBase() { var id: UUID? = null
                @Handles(Own::class) fun evolve(e: Any) { log += "evolve:" + e::class.simpleName } }
        """, """fun scenario(): String { val ev = Evolvers.forAggregate(Workflow::class.java); return fold(ev, BaseHandled(1), Shared(1), Own(1))!!.log.joinToString() + "|" + handled(ev) }""")
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty(), r.diagnostics.toString())
        assertEquals("apply:BaseHandled, apply:Shared, evolve:Own|BaseHandled,Own,Shared", r.scenario())
    }

    @Test
    fun an_event_type_both_paths_handle_goes_to_the_inherited_method_first_then_evolve() {
        val r = run("""
            class Workflow : WorkflowBase() { var id: UUID? = null
                @Handles(Own::class, Shared::class) fun evolve(e: EventEnvelope<*>) { log += "evolve:" + e.data()!!::class.simpleName } }
        """, """fun scenario() = fold(Evolvers.forAggregate(Workflow::class.java), Shared(1), BaseHandled(1))!!.log.joinToString()""")
        assertTrue(r.ok, r.messages)
        assertEquals("apply:Shared, evolve:Shared, apply:BaseHandled", r.scenario())
    }

    @Test
    fun evolve_naming_an_interface_of_an_inherited_event_type_also_receives_it() {
        val r = run("""
            class Workflow : WorkflowBase() { var id: UUID? = null
                @Handles(ISharedMarker::class) fun evolve(e: Any) { log += "evolve:" + e::class.simpleName } }
        """, """fun scenario() = fold(Evolvers.forAggregate(Workflow::class.java), Shared(1))!!.log.joinToString()""")
        assertTrue(r.ok, r.messages)
        assertEquals("apply:Shared, evolve:Shared", r.scenario())
    }

    @Test
    fun a_catch_all_evolve_keeps_an_empty_event_type_filter() {
        val r = run("""
            class Workflow : WorkflowBase() { var id: UUID? = null; var count = 0
                fun evolve(e: Any) { count++ } }
        """, """fun scenario(): String { val ev = Evolvers.forAggregate(Workflow::class.java); val w = fold(ev, BaseHandled(1))!!; return w.log.joinToString() + ":" + w.count + "|" + handled(ev) }""")
        assertTrue(r.ok, r.messages)
        assertEquals("apply:BaseHandled:1|", r.scenario())
        assertTrue(r.messages.contains("CSJVM003"), "a catch-all evolve is said, as info")
    }

    @Test
    fun immutable_evolve_returning_the_aggregate() {
        val r = run("""
            class Workflow : WorkflowBase() { var id: UUID? = null
                @Handles(Own::class) fun evolve(e: EventEnvelope<*>): Workflow { log += "evolve"; return this } }
        """, """fun scenario() = fold(Evolvers.forAggregate(Workflow::class.java), BaseHandled(1), Own(1))!!.log.joinToString()""")
        assertTrue(r.ok, r.messages)
        assertEquals("apply:BaseHandled, evolve", r.scenario())
    }

    @Test
    fun async_evolve_forms_mutable() {
        val r = run("""
            class Workflow : WorkflowBase() { var id: UUID? = null
                suspend fun evolve(e: Any) { kotlinx.coroutines.yield(); log += "evolve:" + e::class.simpleName } }
        """, """fun scenario() = foldAsync(suspendEvolverFor(Workflow::class.java), null, BaseHandled(1), Own(1))!!.log.joinToString()""")
        assertTrue(r.ok, r.messages)
        assertEquals("apply:BaseHandled, evolve:BaseHandled, evolve:Own", r.scenario())
    }

    @Test
    fun async_evolve_forms_returning() {
        val r = run("""
            class Workflow : WorkflowBase() { var id: UUID? = null
                @Handles(Own::class) suspend fun evolve(e: EventEnvelope<*>): Workflow { log += "evolve"; return this } }
        """, """fun scenario() = foldAsync(suspendEvolverFor(Workflow::class.java), null, Own(1))!!.log.joinToString()""")
        assertTrue(r.ok, r.messages)
        assertEquals("evolve", r.scenario())
    }

    @Test
    fun an_async_inherited_apply_makes_a_sync_evolve_dispatcher_async() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class BaseAsyncHandled(val n: Int)
            data class Own(val n: Int)
            abstract class AsyncBase { val log = ArrayList<String>(); suspend fun apply(e: BaseAsyncHandled) { log += "apply" } }
            class Workflow : AsyncBase() { var id: UUID? = null; @Handles(Own::class) fun evolve(e: Any) { log += "evolve" } }
            fun scenario() = foldAsync(suspendEvolverFor(Workflow::class.java), null, BaseAsyncHandled(1), Own(1))!!.log.joinToString()
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.generatedFor("Workflow")!!.contains("SuspendEvolver"))
        assertEquals("apply, evolve", r.scenario())
    }

    @Test
    fun an_inherited_should_delete_uses_the_determine_action_contract() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class BaseHandled(val n: Int)
            data class Removed(val n: Int)
            abstract class DelBase { val log = ArrayList<String>(); fun apply(e: BaseHandled) { log += "apply" }; fun shouldDelete(e: Removed) = true }
            class Workflow : DelBase() { var id: UUID? = null; fun evolve(e: Any) { log += "evolve" } }
            fun scenario(): String { val ev = Evolvers.forAggregate(Workflow::class.java); return "${'$'}{fold(ev, BaseHandled(1), Removed(1))}" }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("null", r.scenario())
    }

    @Test
    fun an_inherited_should_delete_with_an_async_evolve_uses_the_async_determine_action_contract() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class Removed(val n: Int)
            data class Own(val n: Int)
            abstract class DelBase { fun shouldDelete(e: Removed) = true }
            class Workflow : DelBase() { var id: UUID? = null; var n = 0; suspend fun evolve(e: Any) { n++ } }
            fun scenario(): String { val ev = suspendEvolverFor(Workflow::class.java); return "${'$'}{foldAsync(ev, null, Own(1))!!.n}:${'$'}{foldAsync(ev, null, Own(1), Removed(1))}" }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("1:null", r.scenario())
    }

    @Test
    fun conventional_methods_the_type_declares_itself_are_still_left_to_evolve() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class BaseHandled(val n: Int)
            class Workflow { var id: UUID? = null; val log = ArrayList<String>()
                fun apply(e: BaseHandled) { log += "apply" }
                fun evolve(e: Any) { log += "evolve" } }
            fun scenario(): String { val ev = Evolvers.forAggregate(Workflow::class.java); return fold(ev, BaseHandled(1))!!.log.joinToString() + "|" + handled(ev) }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("evolve|", r.scenario())
    }
}
