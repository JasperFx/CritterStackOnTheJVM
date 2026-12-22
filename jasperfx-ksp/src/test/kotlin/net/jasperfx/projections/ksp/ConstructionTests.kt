package net.jasperfx.projections.ksp

import net.jasperfx.events.EventEnvelope

import net.jasperfx.projections.ksp.Harness.kotlin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of NonPublicConstructorAccessorTests (#1188). .NET calls a non-public parameterless constructor through
 * [UnsafeAccessor]; the JVM evolver caches one reflective Constructor per generated file (ctor body and initializers
 * run). Kotlin `internal` is called directly. An aggregate with no parameterless constructor gets no uninitialized
 * object on the JVM (see AggregateEvolverGeneratorTests.apply_returning_aggregate_without_parameterless_ctor...).
 */
class NonPublicConstructorAccessorTests {
    private fun agg(modifier: String) = kotlin("""
        package t
        import net.jasperfx.projections.*
        import net.jasperfx.events.*
        import java.util.UUID
        data class NameAdded(val name: String)
        open class A $modifier constructor() { var id: UUID? = null; private val names = arrayListOf("init"); fun apply(e: NameAdded) { names += e.name }; fun names() = names.joinToString() }
        fun scenario() = fold(Evolvers.forAggregate(A::class.java), NameAdded("x"))!!.names()
    """)

    @ParameterizedTest
    @ValueSource(strings = ["private", "protected"])
    fun a_non_public_parameterless_constructor_is_called_through_an_unsafe_accessor(modifier: String) {
        val r = Harness.run(agg(modifier))
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty(), r.diagnostics.toString())
        assertTrue(r.generatedFor("A")!!.contains("getDeclaredConstructor()"))
        assertEquals("init, x", r.scenario()) // the initializer ran
    }

    @Test
    fun a_non_public_parameterless_constructor_is_called_through_an_unsafe_accessor_internal_is_direct() {
        val r = Harness.run(agg("internal"))
        assertTrue(r.ok, r.messages)
        assertFalse(r.generatedFor("A")!!.contains("getDeclaredConstructor()"))
        assertEquals("init, x", r.scenario())
    }

    @Test
    fun a_public_parameterless_constructor_is_still_called_directly() {
        val r = Harness.run(agg("public"))
        assertTrue(r.ok, r.messages)
        assertTrue(r.generatedFor("A")!!.contains("t.A()")); assertFalse(r.generatedFor("A")!!.contains("getDeclaredConstructor"))
        assertEquals("init, x", r.scenario())
    }

    /** ADAPT: no GetUninitializedObject on the JVM; an apply-only first event is a runtime error naming the event. */
    @Test
    fun an_aggregate_with_no_parameterless_constructor_still_uses_an_uninitialized_object() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class Started(val at: Int)
            data class NameAdded(val name: String)
            data class A(val id: UUID, val names: List<String> = emptyList()) {
                fun apply(e: NameAdded) = copy(names = names + e.name)
                companion object { fun create(e: EventEnvelope<Started>) = A(e.streamId()) } }
            fun scenario() = runCatching { fold(Evolvers.forAggregate(A::class.java), NameAdded("x")) }.exceptionOrNull()!!.message!!
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("t.NameAdded arrived before any event that creates A", r.scenario())
    }

    @Test
    fun a_projection_over_an_aggregate_with_a_private_constructor_gets_the_accessor_in_its_own_file() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class NameAdded(val name: String)
            class Doc private constructor() { var name = "" }
            class P1 : SingleStreamProjection<Doc, UUID, Any>() { fun apply(e: NameAdded, d: Doc) { d.name = "1" + e.name } }
            class P2 : SingleStreamProjection<Doc, UUID, Any>() { fun apply(e: NameAdded, d: Doc) { d.name = "2" + e.name } }
            fun scenario() = fold(Evolvers.forProjection<Doc>(P1()), NameAdded("a"))!!.name + fold(Evolvers.forProjection<Doc>(P2()), NameAdded("b"))!!.name
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty(), r.diagnostics.toString())
        assertTrue(r.generatedFor("P1")!!.contains("CTOR") && r.generatedFor("P2")!!.contains("CTOR"))
        assertEquals("1a2b", r.scenario())
    }

    @Test
    fun a_generic_aggregate_keeps_the_uninitialized_object_path() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class NameAdded(val name: String)
            class Doc<T> private constructor() { var name = "" }
            class P : SingleStreamProjection<Doc<Int>, UUID, Any>() { fun apply(e: NameAdded, d: Doc<Int>) { d.name = e.name } }
            fun scenario() = fold(Evolvers.forProjection<Doc<Int>>(P()), NameAdded("g"))!!.name
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("g", r.scenario())
    }
}

/** Port of StringIdentityConstructorTests (marten#3942): a one-value constructor is not an implicit create. */
class StringIdentityConstructorTests {
    private fun widget(param: String) = kotlin("""
        package t
        import net.jasperfx.projections.*
        import net.jasperfx.events.*
        enum class WidgetStatus { ON, OFF }
        data class WidgetCreated(val name: String)
        data class WidgetRenamed(val name: String)
        class Widget() { var id: String? = null; var name = ""
            constructor(value: $param) : this()
            fun apply(e: WidgetRenamed) { name = e.name }
            companion object { fun create(e: EventEnvelope<WidgetCreated>) = Widget().also { it.name = e.data().name } } }
        fun scenario() = handled(Evolvers.forAggregate(Widget::class.java))
    """)

    @ParameterizedTest
    @ValueSource(strings = ["String", "Int", "Boolean", "java.math.BigDecimal", "Any", "WidgetStatus", "Int?", "WidgetStatus?", "Array<String>", "Pair<Int, String>", "List<String>", "java.util.UUID"])
    fun a_value_constructor_parameter_is_not_an_event_type(param: String) {
        val r = Harness.run(widget(param))
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty(), r.diagnostics.toString())
        assertEquals("WidgetCreated,WidgetRenamed", r.scenario())
    }

    @Test
    fun an_event_shaped_constructor_is_still_an_event_type() {
        val r = Harness.run(widget("WidgetRenamed"))
        assertTrue(r.ok, r.messages)
        assertEquals("WidgetCreated,WidgetRenamed", r.scenario()) // listed (already, through its apply), and creates
    }
}

/**
 * Port of RequiredMemberConstructionTests / RequiredMemberInitializerTests (#1087). C# `required` members become
 * Kotlin constructor parameters with defaults: the aggregate is built through its constructor, so every initializer
 * runs. The `[SetsRequiredMembers]` and required-member compile cases are C#-only.
 */
class RequiredMemberConstructionTests {
    @Test
    fun required_members_are_built_through_the_constructor_so_initializers_run() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class Created(val id: UUID)
            data class Touched(val id: UUID, val email: String)
            data class Doc(val id: UUID = UUID(0, 0), val emails: List<String> = listOf("seed"))
            class P : SingleStreamProjection<Doc, UUID, Any>() {
                fun create(e: Created) = Doc(e.id)
                fun apply(e: Touched, d: Doc) = d.copy(emails = d.emails + e.email) }
            fun scenario() = fold(Evolvers.forProjection<Doc>(P()), Touched(ID, "a@b"))!!.emails.joinToString()
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("seed, a@b", r.scenario())
    }

    @Test
    fun a_catch_all_create_does_not_make_apply_fallback_arms_unreachable() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class Created(val id: UUID)
            data class Touched(val email: String)
            class Doc(var emails: String = "")
            class P : SingleStreamProjection<Doc, UUID, Any>() {
                fun create(e: Created) = Doc("c")
                fun create(e: Any): Doc? = null
                fun apply(e: Touched, d: Doc) { d.emails += e.email } }
            fun scenario(): String { val ev = Evolvers.forProjection<Doc>(P()); return "${'$'}{fold(ev, Touched("x"))}:${'$'}{fold(ev, Created(ID), Touched("x"))!!.emails}" }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("null:cx", r.scenario())
    }

    @Test
    fun a_create_for_an_interface_owns_the_missing_aggregate_case_for_its_implementations() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            interface IDocEvent
            data class Renamed(val name: String) : IDocEvent
            class Doc(var name: String = "default")
            class P : SingleStreamProjection<Doc, UUID, Any>() {
                fun create(e: IDocEvent) = Doc("created")
                fun apply(e: Renamed, d: Doc) { d.name += "+" + e.name } }
            fun scenario() = fold(Evolvers.forProjection<Doc>(P()), Renamed("a"), Renamed("b"))!!.name
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("created+b", r.scenario()) // Renamed first: the interface create builds it, apply skipped for that event
    }
}

class RequiredMemberInitializerTests {
    @Test
    fun every_required_member_initializer_runs_because_the_aggregate_is_built_through_its_constructor() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class OrderPlaced(val n: Int)
            data class LinePlaced(val sku: String)
            class Order(
                val tags: MutableList<String> = mutableListOf(),
                val map: MutableMap<String, Int> = mutableMapOf("a" to 1),
                val answer: Int = 42,
                val max: Int = Int.MAX_VALUE,
                val nothing: String? = null,
                val key: UUID = UUID(1, 2),
                val arr: IntArray = intArrayOf(1, 2, 3),
                val cast: Long = 7.toLong(),
            ) { var id: UUID? = null; fun apply(e: LinePlaced) { tags += e.sku } }
            fun scenario(): String { val o = fold(Evolvers.forAggregate(Order::class.java), LinePlaced("x"))!!
                return listOf(o.tags, o.map, o.answer, o.max, o.nothing, o.key, o.arr.toList(), o.cast).joinToString("|") }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("[x]|{a=1}|42|2147483647|null|00000000-0000-0001-0000-000000000002|[1, 2, 3]|7", r.scenario())
    }
}

/** Port of OwnDispatchOverrideTests: overriding evolve / evolveAsync opts out entirely, with no diagnostic. */
class OwnDispatchOverrideTests {
    private val base = """
        package t
        import net.jasperfx.projections.*
        import net.jasperfx.events.*
        import java.util.UUID
        import java.util.concurrent.CompletionStage
        import java.util.concurrent.CompletableFuture
        data class MyEvent(val n: Int)
        class MyAggregate(var n: Int = 0)
    """

    @Test
    fun a_non_partial_projection_that_overrides_evolve_is_left_alone_evolve() {
        val r = Harness.run(kotlin(base + """
            class P : SingleStreamProjection<MyAggregate, UUID, Any>() {
                override fun evolve(snapshot: MyAggregate?, id: UUID, event: EventEnvelope<out Any>): MyAggregate? = snapshot }
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.generated.isEmpty(), r.generated.keys.toString()); assertTrue(r.diagnostics.isEmpty())
    }

    @Test
    fun a_non_partial_projection_that_overrides_evolve_is_left_alone_evolve_async() {
        val r = Harness.run(kotlin(base + """
            class P : SingleStreamProjection<MyAggregate, UUID, Any>() {
                override fun evolveAsync(snapshot: MyAggregate?, id: UUID, session: ProjectionSession, event: EventEnvelope<out Any>): CompletionStage<MyAggregate> = CompletableFuture.completedFuture(snapshot) }
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.generated.isEmpty()); assertTrue(r.diagnostics.isEmpty())
    }

    @Test
    fun a_non_partial_projection_that_overrides_evolve_and_has_conventional_methods_is_left_alone() {
        val r = Harness.run(kotlin(base + """
            class P : SingleStreamProjection<MyAggregate, UUID, Any>() {
                override fun evolve(snapshot: MyAggregate?, id: UUID, event: EventEnvelope<out Any>): MyAggregate? = snapshot
                fun apply(e: MyEvent, a: MyAggregate) { a.n += e.n } }
            fun scenario() = "${'$'}{fold(Evolvers.forProjection<MyAggregate>(P()), MyEvent(1))}"
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.generated.isEmpty()); assertTrue(r.diagnostics.isEmpty())
        assertEquals("null", r.scenario()) // the hand-written evolve is what runs
    }

    @Test
    fun a_di_activated_projection_that_overrides_evolve_is_left_alone() {
        val r = Harness.run(kotlin(base + """
            interface SecondaryStore
            class P(private val store: SecondaryStore) : SingleStreamProjection<MyAggregate, UUID, Any>() {
                override fun evolve(snapshot: MyAggregate?, id: UUID, event: EventEnvelope<out Any>): MyAggregate? = snapshot
                fun apply(e: MyEvent, a: MyAggregate) {} }
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.generated.isEmpty()); assertTrue(r.diagnostics.isEmpty())
    }
}

/** Port of EvolverInstanceBindingTests (#653): the evolver dispatches through the registered projection instance. */
class EvolverInstanceBindingTests {
    @Test
    fun di_activated_projection_dispatches_through_the_registered_instance() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            interface SecondaryStore { val prefix: String }
            data class CreateEvent(val name: String)
            data class MyEvent(val n: Int)
            class MyAggregate(var name: String = "", var n: Int = 0)
            class DiActivated(private val store: SecondaryStore) : SingleStreamProjection<MyAggregate, UUID, Any>() {
                fun create(e: CreateEvent) = MyAggregate(store.prefix + e.name)
                fun apply(e: MyEvent, a: MyAggregate) { a.n += e.n } }
            fun scenario() = fold(Evolvers.forProjection<MyAggregate>(DiActivated(object : SecondaryStore { override val prefix = "registered:" })), CreateEvent("x"), MyEvent(2))!!.let { it.name + it.n }
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.generatedFor("DiActivated")!!.contains("(private val projection: t.DiActivated)"))
        assertEquals("registered:x2", r.scenario())
    }
}

/** Port of PartialRequirementTests (#650): no `partial` on the JVM; the C#-only member-injection cases are N/A. */
class PartialRequirementTests {
    @Test
    fun generates_evolver_for_non_partial_projection() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class MyEvent(val n: Int)
            class MyAggregate(var n: Int = 0)
            class NonPartial : SingleStreamProjection<MyAggregate, UUID, Any>() { fun apply(e: MyEvent, a: MyAggregate) { a.n += e.n } }
            fun scenario() = fold(Evolvers.forProjection<MyAggregate>(NonPartial()), MyEvent(3))!!.n.toString()
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty()); assertEquals("3", r.scenario())
    }

    @Test
    fun generates_evolver_for_non_partial_projection_with_static_methods() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class CreateEvent(val n: Int)
            data class MyEvent(val n: Int)
            class MyAggregate(var n: Int = 0)
            class NonPartialStatic : SingleStreamProjection<MyAggregate, UUID, Any>() {
                companion object { fun create(e: CreateEvent) = MyAggregate(e.n); fun apply(e: MyEvent, a: MyAggregate) { a.n += e.n } } }
            fun scenario() = fold(Evolvers.forProjection<MyAggregate>(NonPartialStatic()), CreateEvent(1), MyEvent(3))!!.n.toString()
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.generatedFor("NonPartialStatic")!!.contains("t.NonPartialStatic.create(data)"))
        assertEquals("4", r.scenario())
    }

    @Test
    fun non_partial_di_activated_projection_dispatches_through_the_registered_instance() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            interface SecondaryStore
            data class MyEvent(val n: Int)
            class MyAggregate(var n: Int = 0)
            class NonPartialDi(val store: SecondaryStore) : SingleStreamProjection<MyAggregate, UUID, Any>() { fun apply(e: MyEvent, a: MyAggregate) { a.n += e.n } }
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.generatedFor("NonPartialDi")!!.contains("(private val projection: t.NonPartialDi)"))
    }
}

/** Port of UnnameableAggregateShapeTests (#1194, JFXEVT008), on Kotlin's visibility rules. */
class UnnameableAggregateShapeTests {
    private fun r(src: String) = Harness.run(kotlin("""
        package t
        import net.jasperfx.projections.*
        import net.jasperfx.events.*
        import java.util.UUID
        data class NameAdded(val name: String)
        $src
    """))

    @Test
    fun an_open_generic_aggregate_with_apply_methods_is_skipped_with_a_warning() {
        val x = r("class Agg<T> { var id: UUID? = null; fun apply(e: NameAdded) {} }")
        assertTrue(x.ok, x.messages); assertTrue(x.generated.isEmpty())
        val w = x.warnings("JFXEVT008").single(); assertTrue(w.contains("'Agg'") && w.contains("it is an open generic type") && w.contains("closed form"), w)
    }

    @Test
    fun an_open_generic_aggregate_with_an_evolve_method_is_skipped_with_a_warning() {
        val x = r("class Agg<T> { var id: UUID? = null; fun evolve(e: EventEnvelope<*>): Agg<T> = this }")
        assertTrue(x.ok, x.messages); assertTrue(x.generated.isEmpty()); assertEquals(1, x.warnings("JFXEVT008").size)
    }

    @ParameterizedTest
    @ValueSource(strings = ["private", "protected"])
    fun an_aggregate_nested_behind_restricted_accessibility_is_skipped_with_a_warning(modifier: String) {
        val x = r("open class Outer { $modifier class Agg { var id: UUID? = null; fun apply(e: NameAdded) {} } }")
        assertTrue(x.ok, x.messages); assertTrue(x.generated.isEmpty())
        val w = x.warnings("JFXEVT008").single(); assertTrue(w.contains("it is declared $modifier") && w.contains("internal or public"), w)
    }

    @Test
    fun a_public_aggregate_inside_a_private_class_is_skipped_with_a_warning() {
        val x = r("class Host { private class Holder { class Agg { var id: UUID? = null; fun apply(e: NameAdded) {} } } }")
        assertTrue(x.ok, x.messages); assertTrue(x.generated.isEmpty())
        assertTrue(x.warnings("JFXEVT008").single().contains("its containing type 'Holder' is declared private"))
    }

    /** ADAPT: a Kotlin nested (non-inner) class inside a generic outer IS nameable: it is generated, no warning. */
    @Test
    fun an_aggregate_nested_inside_an_open_generic_type_is_skipped_with_a_warning_but_kotlin_can_name_it() {
        val x = r("class Outer<T> { class Agg { var id: UUID? = null; var n = \"\"; fun apply(e: NameAdded) { n = e.name } } }\nfun scenario() = fold(Evolvers.forAggregate(Outer.Agg::class.java), NameAdded(\"x\"))!!.n")
        assertTrue(x.ok, x.messages); assertTrue(x.warnings("JFXEVT008").isEmpty())
        assertEquals("x", x.scenario())
    }

    @ParameterizedTest
    @ValueSource(strings = ["internal", "public"])
    fun a_nested_aggregate_reachable_from_the_assembly_still_gets_an_evolver(modifier: String) {
        val x = r("internal class Outer { $modifier class Agg { var id: UUID? = null; var n = \"\"; fun apply(e: NameAdded) { n = e.name } } }\nfun scenario() = fold(Evolvers.forAggregate(Outer.Agg::class.java), NameAdded(\"y\"))!!.n")
        assertTrue(x.ok, x.messages); assertTrue(x.warnings("JFXEVT008").isEmpty())
        assertNotNull(x.generated["Outer_AggEvolver.kt"]); assertEquals("y", x.scenario())
    }

    @Test
    fun a_partial_projection_over_a_closed_form_quiets_the_warning() {
        val x = r("""
            data class Renamed(val name: String)
            class Agg<T>(var name: String = "")
            class AggProjection : SingleStreamProjection<Agg<Int>, UUID, Any>() { fun apply(doc: Agg<Int>, e: Renamed) { doc.name = e.name } }
            fun scenario() = fold(Evolvers.forProjection<Agg<Int>>(AggProjection()), Renamed("z"))!!.name
        """)
        assertTrue(x.ok, x.messages); assertTrue(x.warnings("JFXEVT008").isEmpty()); assertEquals("z", x.scenario())
    }
}

/** Port of ValueTypeAggregateDiagnosticTests (jasperfx#1404): C# structs → Kotlin `@JvmInline value class`. */
class ValueTypeAggregateDiagnosticTests {
    @Test
    fun a_record_struct_with_conventional_methods_is_reported_at_its_declaration_when_nothing_registers_it() {
        val r = Harness.run(kotlin("""
            package t
            import java.util.UUID
            data class ProbeDeposited(val amount: Long)
            @JvmInline value class ProbeAccount(val id: UUID) { fun apply(e: ProbeDeposited): ProbeAccount = this }
        """))
        assertFalse(r.ok)
        val e = r.errors("JFXEVT020").single(); assertTrue(e.contains("'ProbeAccount' is a value class") && e.contains("must be reference types"), e)
        assertTrue(r.generated.isEmpty())
    }

    @Test
    fun a_projection_over_a_value_type_aggregate_is_reported_at_the_projection() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class ProbeOpened(val id: UUID)
            data class ProbeDeposited(val amount: Long)
            @JvmInline value class ProbeAccount(val balance: Long)
            class ProbeAccountProjection : SingleStreamProjection<ProbeAccount, UUID, Any>() {
                fun create(e: ProbeOpened) = ProbeAccount(0)
                fun apply(a: ProbeAccount, e: ProbeDeposited) = ProbeAccount(a.balance + e.amount) }
        """))
        assertFalse(r.ok)
        assertTrue(r.errors("JFXEVT020").single().contains("Subject.kt:8:"), r.diagnostics.toString()) // the projection's line
    }

    @ParameterizedTest
    @ValueSource(strings = ["data class", "class"])
    fun a_reference_type_aggregate_still_gets_its_evolver(kind: String) {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class ProbeOpened(val id: UUID)
            data class ProbeDeposited(val amount: Long)
            @Aggregate $kind ProbeAccount(val id: UUID, val balance: Long) {
                fun apply(e: ProbeDeposited) = ProbeAccount(id, balance + e.amount)
                companion object { fun create(e: ProbeOpened) = ProbeAccount(e.id, 0) } }
            fun scenario() = fold(Evolvers.forAggregate(ProbeAccount::class.java), ProbeOpened(ID), ProbeDeposited(5))!!.balance.toString()
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.ids().isEmpty()); assertEquals("5", r.scenario())
    }
}
