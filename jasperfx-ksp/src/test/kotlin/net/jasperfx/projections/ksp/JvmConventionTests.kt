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

    // ---- #55: an own evolve with an event type is handed the events of that type only ----

    /** [ship] is the aggregate `Ship`. `Noted` is in neither event hierarchy; `withoutData` is an envelope with none. */
    private fun foreignEvents(ship: String, scenario: String): String {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            sealed interface ShipEvent
            data class Departed(val port: String) : ShipEvent
            data class Arrived(val port: String) : ShipEvent
            interface CargoEvent
            data class Loaded(val tons: Int) : CargoEvent
            class Noted
            class WithoutData(val inner: EventEnvelope<*>) : java.lang.reflect.InvocationHandler {
                override fun invoke(proxy: Any, method: java.lang.reflect.Method, args: Array<out Any?>?): Any? =
                    if (method.name == "data") null else method.invoke(inner, *(args ?: emptyArray()))
            }
            val withoutData = java.lang.reflect.Proxy.newProxyInstance(EventEnvelope::class.java.classLoader, arrayOf(EventEnvelope::class.java),
                WithoutData(EventEnvelope.of(Noted(), 1L, 1L, ID))) as EventEnvelope<*>
            abstract class Base { val log = ArrayList<String>(); fun apply(e: Departed) { log += "apply:" + e.port }; fun apply(e: Noted) { log += "apply:noted" } }
            $ship
            fun scenario(): String { $scenario }
        """))
        assertTrue(r.ok, r.messages)
        return r.scenario()
    }

    @Test
    fun an_own_evolve_of_a_sealed_type_ignores_an_event_outside_it() {
        assertEquals("a,b|null", foreignEvents(
            "class Ship { var id: UUID? = null; val ports = ArrayList<String>(); fun evolve(e: ShipEvent) { ports += when (e) { is Departed -> e.port; is Arrived -> e.port } } }",
            """val ev = Evolvers.forAggregate(Ship::class.java)
               return fold(ev, Noted(), Departed("a"), Noted(), Arrived("b"), Noted())!!.ports.joinToString(",") + "|" + fold(ev, Noted())"""))
    }

    @Test
    fun an_own_suspend_evolve_of_a_sealed_type_ignores_an_event_outside_it() {
        assertEquals("a,b|null", foreignEvents(
            "class Ship { var id: UUID? = null; val ports = ArrayList<String>(); suspend fun evolve(e: ShipEvent) { kotlinx.coroutines.yield(); ports += when (e) { is Departed -> e.port; is Arrived -> e.port } } }",
            """val ev = Evolvers.generatedFor(Ship::class.java, null) as SuspendEvolver<Ship>
               return foldAsync(ev, null, Noted(), Departed("a"), Noted(), Arrived("b"), Noted())!!.ports.joinToString(",") + "|" + foldAsync(ev, null, Noted())"""))
    }

    @Test
    fun an_own_evolve_of_an_open_interface_ignores_an_event_outside_it() {
        assertEquals("7|null", foreignEvents(
            "data class Ship(val id: UUID? = null, val tons: Int = 0) { fun evolve(e: CargoEvent): Ship = copy(tons = tons + (e as Loaded).tons) }",
            """val ev = Evolvers.forAggregate(Ship::class.java)
               return "" + fold(ev, Noted(), Loaded(3), Noted(), Loaded(4), Noted())!!.tons + "|" + fold(ev, Noted())"""))
    }

    @Test
    fun an_own_evolve_of_a_typealias_ignores_an_event_outside_what_it_stands_for() {
        assertEquals("7", foreignEvents(
            """typealias Cargo = CargoEvent
               class Ship { var id: UUID? = null; var tons = 0; fun evolve(e: Cargo) { tons += (e as Loaded).tons } }""",
            """return "" + fold(Evolvers.forAggregate(Ship::class.java), Noted(), Loaded(3), Noted(), Loaded(4))!!.tons"""))
    }

    @Test
    fun an_own_evolve_with_an_event_type_ignores_an_event_without_data() {
        assertEquals("a|null", foreignEvents(
            "class Ship { var id: UUID? = null; val ports = ArrayList<String>(); fun evolve(e: ShipEvent) { ports += (e as Departed).port } }",
            """val ev = Evolvers.forAggregate(Ship::class.java)
               return ev.evolve(fold(ev, Departed("a")), ID, withoutData)!!.ports.joinToString(",") + "|" + ev.evolve(null, ID, withoutData)"""))
        assertEquals("a|null", foreignEvents(
            "class Ship { var id: UUID? = null; val ports = ArrayList<String>(); suspend fun evolve(e: ShipEvent) { ports += (e as Departed).port } }",
            """val ev = Evolvers.generatedFor(Ship::class.java, null) as SuspendEvolver<Ship>
               return kotlinx.coroutines.runBlocking { ev.evolve(foldAsync(ev, null, Departed("a")), ID, null, withoutData)!!.ports.joinToString(",") + "|" + ev.evolve(null, ID, null, withoutData) }"""))
    }

    @Test
    fun an_own_evolve_beside_inherited_handlers_sees_the_events_of_its_type_as_before() {
        assertEquals("apply:a,evolve:Departed,apply:noted,evolve:Arrived", foreignEvents(
            "class Ship : Base() { var id: UUID? = null; fun evolve(e: ShipEvent) { log += \"evolve:\" + e::class.simpleName } }",
            """return fold(Evolvers.forAggregate(Ship::class.java), Departed("a"), Noted(), Arrived("b"))!!.log.joinToString(",")"""))
    }

    /** With an open type the processor cannot tell that the event of the inherited `apply` is never one, so the generated code asks. */
    @Test
    fun an_own_evolve_of_an_open_interface_is_not_called_after_an_inherited_apply_of_an_event_outside_it() {
        assertEquals("evolve:Loaded,apply:noted,evolve:Loaded", foreignEvents(
            "class Ship : Base() { var id: UUID? = null; fun evolve(e: CargoEvent) { log += \"evolve:\" + e::class.simpleName } }",
            """return fold(Evolvers.forAggregate(Ship::class.java), Loaded(1), Noted(), Loaded(2))!!.log.joinToString(",")"""))
        assertEquals("evolve:Loaded,apply:noted,evolve:Loaded", foreignEvents(
            "class Ship : Base() { var id: UUID? = null; suspend fun evolve(e: CargoEvent) { kotlinx.coroutines.yield(); log += \"evolve:\" + e::class.simpleName } }",
            """return foldAsync(Evolvers.generatedFor(Ship::class.java, null) as SuspendEvolver<Ship>, null, Loaded(1), Noted(), Loaded(2))!!.log.joinToString(",")"""))
    }

    /** The inherited `apply` returns a new aggregate: that one comes out, not the one it was handed. An event that is both reaches both. */
    @Test
    fun the_aggregate_an_inherited_apply_returns_is_kept_when_the_own_evolve_is_not_called() {
        val ship = """class Both : CargoEvent
               abstract class Returning { var id: UUID? = null; var log = ""
                   fun apply(e: Noted): Ship = Ship(log + "noted"); fun apply(e: Both): Ship = Ship(log + ",both") }
               class Ship(text: String = "") : Returning() { init { log = text }
                   fun evolve(e: CargoEvent): Ship = Ship(log + ";evolved") }"""
        assertEquals("noted|noted,both;evolved", foreignEvents(ship,
            """val ev = Evolvers.forAggregate(Ship::class.java)
               return fold(ev, Noted())!!.log + "|" + fold(ev, Noted(), Both())!!.log"""))
        assertEquals("noted|noted,both;evolved", foreignEvents(ship.replace("fun evolve", "suspend fun evolve"),
            """val ev = Evolvers.generatedFor(Ship::class.java, null) as SuspendEvolver<Ship>
               return foldAsync(ev, null, Noted())!!.log + "|" + foldAsync(ev, null, Noted(), Both())!!.log"""))
    }

    @Test
    fun an_own_evolve_of_any_event_or_of_the_wrapper_is_handed_every_event_as_before() {
        assertEquals("3", foreignEvents(
            "class Ship { var id: UUID? = null; var n = 0; fun evolve(e: Any) { n++ } }",
            """return "" + fold(Evolvers.forAggregate(Ship::class.java), Noted(), Departed("a"), Noted())!!.n"""))
        assertEquals("4", foreignEvents(
            "class Ship { var id: UUID? = null; var n = 0; fun evolve(e: EventEnvelope<*>) { n++ } }",
            """val ev = Evolvers.forAggregate(Ship::class.java)
               return "" + ev.evolve(fold(ev, Noted(), Departed("a"), Noted()), ID, withoutData)!!.n"""))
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

    // ---- #46: which method an event reaches when two could take it. Measured on Marten 10.7.0 (the interop
    //      harness, AggregationEdgeInteropTests); the two kinds of aggregate answer differently, as in .NET. ----

    private val relatedEvents = """
        package t
        import net.jasperfx.projections.*
        import net.jasperfx.events.*
        import java.util.UUID
        open class Base
        class Derived : Base()
        interface Marker
        class Marked : Marker
        class DerivedMarked : Base(), Marker
    """

    @Test
    fun on_a_self_aggregating_type_the_most_specific_handled_type_owns_the_event() {
        val r = Harness.run(kotlin(relatedEvents + """
            class CreateDerived { var id: UUID? = null; var created = 0; var baseApplied = 0
                fun apply(e: Base) { baseApplied++ }
                companion object { @JvmStatic fun create(e: Derived) = CreateDerived().also { it.created = 1 } } }
            class CreateBase { var id: UUID? = null; var created = 0; var derivedApplied = 0
                fun apply(e: Derived) { derivedApplied++ }
                companion object { @JvmStatic fun create(e: Base) = CreateBase().also { it.created = 1 } } }
            fun one(vararg events: Any) = fold(Evolvers.forAggregate(CreateDerived::class.java), *events)!!.let { "${'$'}{it.created}${'$'}{it.baseApplied}" }
            fun two(vararg events: Any) = fold(Evolvers.forAggregate(CreateBase::class.java), *events)!!.let { "${'$'}{it.created}${'$'}{it.derivedApplied}" }
            fun scenario() = listOf(one(Derived(), Derived()), one(Derived(), Base()), one(Base()), one(Base(), Derived()),
                two(Derived()), two(Base(), Derived()), two(Derived(), Derived()), two(Base(), Base())).joinToString(",")
        """))
        assertTrue(r.ok, r.messages)
        // an event with a create of its own reaches no apply of its base; one with an apply of its own is not created by create(Base)
        assertEquals("10,11,01,01,01,11,02,10", r.scenario())
    }

    @Test
    fun on_a_projection_class_a_create_takes_what_it_can_while_there_is_no_aggregate_and_the_applies_after() {
        val r = Harness.run(kotlin(relatedEvents + """
            class One { var id: UUID? = null; var created = 0; var baseApplied = 0 }
            class OneProjection : SingleStreamProjection<One, UUID, Any>() {
                fun create(e: Derived) = One().also { it.created = 1 }
                fun apply(e: Base, doc: One) { doc.baseApplied++ } }
            class Two { var id: UUID? = null; var created = 0; var derivedApplied = 0 }
            class TwoProjection : SingleStreamProjection<Two, UUID, Any>() {
                fun create(e: Base) = Two().also { it.created = 1 }
                fun apply(e: Derived, doc: Two) { doc.derivedApplied++ } }
            fun one(vararg events: Any) = fold(Evolvers.forProjection<One>(OneProjection()), *events)!!.let { "${'$'}{it.created}${'$'}{it.baseApplied}" }
            fun two(vararg events: Any) = fold(Evolvers.forProjection<Two>(TwoProjection()), *events)!!.let { "${'$'}{it.created}${'$'}{it.derivedApplied}" }
            fun scenario() = listOf(one(Derived(), Derived()), one(Derived(), Base()), one(Base()), one(Base(), Derived()),
                two(Derived()), two(Base(), Derived()), two(Derived(), Derived()), two(Base(), Base())).joinToString(",")
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("11,11,01,02,10,11,11,10", r.scenario())
    }

    @Test
    fun a_class_comes_before_an_interface_whatever_the_order_of_the_declarations() {
        val r = Harness.run(kotlin(relatedEvents + """
            class InterfaceFirst { var id: UUID? = null; var marker = 0; var base = 0
                fun apply(e: Marker) { marker++ }
                fun apply(e: Base) { base++ } }
            class ClassFirst { var id: UUID? = null; var marker = 0; var base = 0
                fun apply(e: Base) { base++ }
                fun apply(e: Marker) { marker++ } }
            class Doc { var id: UUID? = null; var marker = 0; var base = 0 }
            class DocProjection : SingleStreamProjection<Doc, UUID, Any>() {
                fun apply(e: Marker, doc: Doc) { doc.marker++ }
                fun apply(e: Base, doc: Doc) { doc.base++ } }
            val events = arrayOf<Any>(Marked(), Base(), Derived(), DerivedMarked())
            fun scenario() = listOf(
                fold(Evolvers.forAggregate(InterfaceFirst::class.java), *events)!!.let { "${'$'}{it.marker}${'$'}{it.base}" },
                fold(Evolvers.forAggregate(ClassFirst::class.java), *events)!!.let { "${'$'}{it.marker}${'$'}{it.base}" },
                fold(Evolvers.forProjection<Doc>(DocProjection()), *events)!!.let { "${'$'}{it.marker}${'$'}{it.base}" }).joinToString(",")
        """))
        assertTrue(r.ok, r.messages)
        // the event that is both goes to the class's apply
        assertEquals("13,13,13", r.scenario())
    }

    @Test
    fun an_apply_of_any_comes_after_every_other_arm() {
        val r = Harness.run(kotlin(relatedEvents + """
            class Agg { var id: UUID? = null; var any = 0; var marker = 0; var base = 0
                fun apply(e: Any) { any++ }
                fun apply(e: Marker) { marker++ }
                fun apply(e: Base) { base++ } }
            fun scenario() = fold(Evolvers.forAggregate(Agg::class.java), Marked(), Base(), DerivedMarked(), "text")!!.let { "${'$'}{it.any}${'$'}{it.marker}${'$'}{it.base}" }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("112", r.scenario())
    }
}
