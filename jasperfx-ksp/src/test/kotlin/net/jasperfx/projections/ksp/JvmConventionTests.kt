package net.jasperfx.projections.ksp

import net.jasperfx.events.EventEnvelope

import net.jasperfx.projections.ksp.Harness.java
import net.jasperfx.projections.ksp.Harness.kotlin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Spike 3: JVM-specific rules with no .NET test to port (Q2, Q4, Q5). */
class JvmConventionTests {

    // ---- Q4: the event set of an explicit evolve, declared instead of scanned ----

    @Test
    fun q4_a_sealed_evolve_parameter_gives_its_leaves_through_a_nested_hierarchy() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            sealed interface ShipEvent
            sealed class Movement : ShipEvent
            data class Departed(val port: String) : Movement()
            data class Arrived(val port: String) : Movement()
            data class Loaded(val tons: Int) : ShipEvent
            class Ship { var id: UUID? = null; var at = ""
                fun evolve(e: ShipEvent) { when (e) { is Departed -> at = "sea"; is Arrived -> at = e.port; is Loaded -> {} } } }
            fun scenario(): String { val ev = Evolvers.forAggregate(Ship::class.java); return fold(ev, Departed("a"), Arrived("b"))!!.at + "|" + handled(ev) }
        """))
        assertTrue(r.ok, r.messages); assertFalse(r.messages.contains("CSJVM003"))
        assertEquals("b|Arrived,Departed,Loaded", r.scenario())
    }

    @Test
    fun q4_handles_on_the_class_declares_the_event_set() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class A(val n: Int); data class B(val n: Int)
            @Handles(A::class, B::class)
            class Agg { var id: UUID? = null; var n = 0; fun evolve(e: EventEnvelope<*>) { n++ } }
            fun scenario() = handled(Evolvers.forAggregate(Agg::class.java))
        """))
        assertTrue(r.ok, r.messages); assertEquals("A,B", r.scenario())
    }

    @Test
    fun q4_an_undeclared_evolve_is_a_catch_all_and_says_so() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            class Agg { var id: UUID? = null; var n = 0; fun evolve(e: Any) { n++ } }
            fun scenario() = "[" + handled(Evolvers.forAggregate(Agg::class.java)) + "]"
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.messages.lines().any { "CSJVM003" in it && "'Agg.evolve' declares no event set" in it }, r.messages)
        assertEquals("[]", r.scenario())
    }

    // ---- Two handlers on the wrapper of two event types that share a simple name ----

    // Marten: Bug_4178_nested_versioned_events_dispatch_to_wrong_projection_apply_overload
    // .classic_naming_dispatches_v1_and_v2_to_separate_apply_overloads, for the generator: the two overloads take
    // EventEnvelope<V1.Created> and EventEnvelope<V2.Created>, and each is a handler of its own
    @Test
    fun two_apply_overloads_on_the_wrapper_of_two_event_types_are_two_handlers() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            class V1 { data class Created(val name: String) }
            class V2 { data class Created(val name: String, val email: String) }
            class Customer { var id: UUID? = null; var v1 = 0; var v2 = 0
                @JvmName("applyV1") fun apply(e: EventEnvelope<V1.Created>) { v1++ }
                @JvmName("applyV2") fun apply(e: EventEnvelope<V2.Created>) { v2++ } }
            fun scenario(): String { val ev = Evolvers.forAggregate(Customer::class.java)
                val c = fold(ev, V1.Created("a"), V2.Created("b", "c"), V2.Created("d", "e"))!!
                return "" + c.v1 + "|" + c.v2 + "|" + ev.handledEventTypes().map { it.name.substringAfterLast('.') }.sorted().joinToString(",") }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("1|2|V1\$Created,V2\$Created", r.scenario())
    }

    // ---- Q5: a bad signature fails the build, naming the method ----

    private fun bad(member: String, extra: String = "") = Harness.run(kotlin("""
        package t
        import net.jasperfx.projections.*
        import net.jasperfx.events.*
        import java.util.UUID
        data class Bumped(val n: Int)
        $extra
        class Agg { var id: UUID? = null
            fun apply(e: Bumped) {}
            $member }
    """))

    @Test
    fun q5_an_unknown_parameter_type_fails_the_build() {
        val r = bad("fun apply(e: Bumped, retries: Int) {}")
        assertFalse(r.ok)
        assertTrue(r.errors("CSJVM001").single().contains("'Agg.apply' is named like a projection handler but has an unsupported parameter 'retries: Int'"), r.diagnostics.toString())
    }

    @Test
    fun q5_should_delete_must_return_boolean() {
        val r = bad("fun shouldDelete(e: Bumped): Int = 1")
        assertFalse(r.ok); assertTrue(r.errors("CSJVM001").single().contains("shouldDelete must return Boolean"))
    }

    @Test
    fun q5_an_instance_create_on_the_aggregate_fails_the_build() {
        val r = bad("fun create(e: Bumped): Agg = this")
        assertFalse(r.ok); assertTrue(r.errors("CSJVM001").single().contains("instance create on the aggregate"))
    }

    @Test
    fun q5_apply_returning_something_else_fails_the_build() {
        val r = bad("fun apply(e: Bumped, m: EventEnvelope<*>): String = \"\"")
        assertFalse(r.ok); assertTrue(r.errors("CSJVM001").single().contains("apply returns Unit (mutates) or the aggregate"))
    }

    @Test
    fun q5_a_string_event_parameter_fails_the_build() {
        val r = bad("fun apply(e: String) {}")
        assertFalse(r.ok); assertTrue(r.errors("CSJVM001").single().contains("event parameter of type 'String'"))
    }

    @Test
    fun q5_an_aggregate_that_can_never_be_created_fails_the_build() {
        val r = Harness.run(kotlin("""
            package t
            import java.util.UUID
            data class Bumped(val n: Int)
            data class Agg(val id: UUID, val n: Int) { fun apply(e: Bumped) = copy(n = n + e.n) }
        """))
        assertFalse(r.ok)
        assertTrue(r.errors("CSJVM002").single().contains("'Agg' can never be created"), r.diagnostics.toString())
    }

    @Test
    fun q5_either_parameter_order_is_accepted() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class A(val n: Int); data class B(val n: Int)
            class Doc(var n: Int = 0)
            class P : SingleStreamProjection<Doc, UUID, Any>() { fun apply(e: A, d: Doc) { d.n += e.n }; fun apply(d: Doc, e: B) { d.n += 10 * e.n } }
            fun scenario() = fold(Evolvers.forProjection<Doc>(P()), A(1), B(2))!!.n.toString()
        """))
        assertTrue(r.ok, r.messages); assertEquals("21", r.scenario())
    }

    @Test
    fun q5_ignore_turns_a_bad_shape_off() {
        val r = bad("@Ignore fun apply(e: Bumped, retries: Int) {}")
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty())
    }

    // ---- Q2: Java sources through KSP ----

    @Test
    fun q2_a_java_aggregate_with_top_level_records_is_processed() {
        val r = Harness.run(
            java("Credited.java", "package j; public record Credited(long amount) {}"),
            java("Started.java", "package j; public record Started(long opening) {}"),
            java("Ledger.java", """
                package j;
                public class Ledger {
                    public java.util.UUID id;
                    public long balance;
                    public static Ledger create(Started e) { Ledger l = new Ledger(); l.balance = e.opening(); return l; }
                    public void apply(Credited e) { balance += e.amount(); }
                }
            """),
            kotlin("""
                package t
                import net.jasperfx.projections.*
                import net.jasperfx.events.*
                fun scenario() = fold(Evolvers.forAggregate(j.Ledger::class.java), j.Started(10), j.Credited(5))!!.balance.toString()
            """))
        assertTrue(r.ok, r.messages)
        assertEquals("15", r.scenario())
    }

    /** A first Gradle build failed on nested-record accessors; it never reproduced (here or in Gradle). Pinned as working. */
    @Test
    fun q2_java_nested_record_events_work() {
        val r = Harness.run(
            java("Events.java", "package j; public final class Events { public record Credited(long amount) {} }"),
            java("Ledger.java", """
                package j;
                public class Ledger {
                    public java.util.UUID id;
                    public long balance;
                    public Ledger() {}
                    public void apply(Events.Credited e) { balance += e.amount(); }
                }
            """),
            kotlin("""
                package t
                import net.jasperfx.projections.*
                import net.jasperfx.events.*
                fun scenario() = fold(Evolvers.forAggregate(j.Ledger::class.java), j.Events.Credited(4))!!.balance.toString()
            """))
        assertTrue(r.ok, r.messages)
        assertEquals("4", r.scenario())
    }
}
