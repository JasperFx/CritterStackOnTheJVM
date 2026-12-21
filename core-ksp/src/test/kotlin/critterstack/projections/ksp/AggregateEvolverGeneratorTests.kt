package critterstack.projections.ksp

import critterstack.events.EventEnvelope

import critterstack.projections.ksp.Harness.kotlin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of JasperFx.Events.SourceGenerator.Tests.AggregateEvolverGeneratorTests: the declaration-analysis cases.
 * Each asserts behaviour (the generated evolver run over events in the snippet's `scenario()`) instead of substrings
 * of generated C#. Not ported: boundary aggregates (DCB, out of scope), C#-only partial/required/record-struct cases,
 * call-site and body-scanning cases (KSP sees declarations only), and EventProjection published types (out of scope).
 */
class AggregateEvolverGeneratorTests {

    @Test
    fun generates_evolve_override_for_partial_projection_all_sync() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            data class CreateEvent(val name: String)
            data class MyEvent(val n: Int)
            class MyAggregate(var name: String = "", var total: Int = 0)
            class AllSync : SingleStreamProjection<MyAggregate, UUID, Any>() {
                fun create(e: CreateEvent): MyAggregate = MyAggregate(e.name)
                fun apply(e: MyEvent, a: MyAggregate) { a.total += e.n }
            }
            fun scenario(): String {
                val ev = Evolvers.forProjection<MyAggregate>(AllSync())
                val a = fold(ev, CreateEvent("x"), MyEvent(2), MyEvent(3))!!
                return "${'$'}{a.name}:${'$'}{a.total}:${'$'}{handled(ev)}"
            }
        """))
        assertTrue(r.ok, r.messages)
        assertNotNull(r.generatedFor("AllSync"))
        assertEquals("x:5:CreateEvent,MyEvent", r.scenario())
    }

    @Test
    fun generates_evolver_for_self_aggregating_type() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            data class MembersJoined(val names: List<String>)
            class QuestParty { var id: UUID? = null; val members = ArrayList<String>(); fun apply(e: MembersJoined) { members += e.names } }
            fun scenario() = fold(Evolvers.forAggregate(QuestParty::class.java), MembersJoined(listOf("a", "b")), MembersJoined(listOf("c")))!!.members.joinToString()
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("a, b, c", r.scenario())
    }

    @Test
    fun emits_async_evolver_for_async_self_aggregating_apply() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            data class SomeEvent(val n: Int)
            class AsyncAgg { var id: UUID? = null; var n = 0; suspend fun apply(e: SomeEvent) { kotlinx.coroutines.yield(); n += e.n } }
            fun scenario() = foldAsync(suspendEvolverFor(AsyncAgg::class.java), null, SomeEvent(4), SomeEvent(5))!!.n.toString()
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.generatedFor("AsyncAgg")!!.contains("SuspendEvolver"))
        assertEquals("9", r.scenario())
    }

    @Test
    fun skips_type_without_id_property() {
        val r = Harness.run(kotlin("""
            package t
            data class SomeEvent(val n: Int)
            class NoId { var n = 0; fun apply(e: SomeEvent) { n += e.n } }
        """))
        assertTrue(r.ok, r.messages)
        assertNull(r.generatedFor("NoId")); assertTrue(r.diagnostics.isEmpty(), r.diagnostics.toString())
    }

    @Test
    fun skips_identity_less_evolve_aggregate_without_boundary_attribute() {
        val r = Harness.run(kotlin("""
            package t
            class NoIdEvolve { var n = 0; fun evolve(e: Any) { n++ } }
        """))
        assertTrue(r.ok, r.messages)
        assertNull(r.generatedFor("NoIdEvolve")); assertTrue(r.ids().none { it == "JFXEVT007" })
    }

    /** ADAPT: [BoundaryAggregate] → @Aggregate (the JVM's "this type is an aggregate" declaration). */
    @Test
    fun reports_a_diagnostic_for_a_boundary_aggregate_with_nothing_to_fold_with() {
        val r = Harness.run(kotlin("""
            package t
            @critterstack.projections.Aggregate
            class EmptyBoundaryState { var name: String = "" }
        """))
        assertFalse(r.ok)
        assertEquals(listOf("JFXEVT007"), r.ids())
        assertTrue(r.errors("JFXEVT007").single().contains("'EmptyBoundaryState'"))
        assertNull(r.generatedFor("EmptyBoundaryState"))
    }

    @Test
    fun skips_identity_less_aggregate_without_boundary_attribute() {
        val r = Harness.run(kotlin("""
            package t
            data class Subscribed(val who: String)
            class SubscriptionState { var who = ""; fun apply(e: Subscribed) { who = e.who } }
        """))
        assertTrue(r.ok, r.messages); assertNull(r.generatedFor("SubscriptionState"))
    }

    @Test
    fun generates_determine_action_for_self_aggregating_with_should_delete() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            object IncrementEvent
            object DeleteEvent
            class Counter { var id: UUID? = null; var n = 0; fun apply(e: IncrementEvent) { n++ }; fun shouldDelete(e: DeleteEvent): Boolean = true }
            fun scenario(): String {
                val ev = Evolvers.forAggregate(Counter::class.java)
                return "${'$'}{fold(ev, IncrementEvent, IncrementEvent)!!.n}:${'$'}{fold(ev, IncrementEvent, DeleteEvent)}"
            }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("2:null", r.scenario())
    }

    /** ADAPT: Kotlin resolves `EventTests.Projections.Day` against a class named EventTests too; generated code must still compile. */
    @Test
    fun emits_global_prefix_so_namespace_shadowing_types_dont_break_compilation() {
        val r = Harness.run(
            kotlin("""
                package eventtests
                class eventtests
            """, "Shadow.kt"),
            kotlin("""
                package eventtests.projections
                import critterstack.projections.*
                import critterstack.events.*
                import java.util.UUID
                data class DayEvent(val n: Int)
                class Day(var total: Int = 0)
                class DayProjection : SingleStreamProjection<Day, UUID, Any>() { fun apply(e: DayEvent, d: Day) { d.total += e.n } }
            """, "Projections.kt"),
            kotlin("""
                package t
                import critterstack.projections.*
                import critterstack.events.*
                fun scenario() = fold(Evolvers.forProjection<eventtests.projections.Day>(eventtests.projections.DayProjection()), eventtests.projections.DayEvent(3))!!.total.toString()
            """))
        assertTrue(r.ok, r.messages)
        assertEquals("3", r.scenario())
    }

    /** ADAPT: string identity, an envelope-taking static create, and shouldDelete on a projection. */
    @Test
    fun partial_projection_with_should_delete_compiles_sync_path() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            data class StartQuest(val name: String)
            data class JoinQuest(val who: String)
            object EndQuest
            data class StringQuest(val id: String, val name: String, val members: List<String> = emptyList())
            class StringQuestProjection : SingleStreamProjection<StringQuest, String, Any>() {
                fun apply(e: JoinQuest, q: StringQuest): StringQuest = q.copy(members = q.members + e.who)
                fun shouldDelete(e: EndQuest): Boolean = true
                companion object { fun create(e: EventEnvelope<StartQuest>) = StringQuest(e.streamId().toString(), e.data().name) }
            }
            fun scenario(): String {
                val ev = Evolvers.forProjection<StringQuest>(StringQuestProjection())
                return "${'$'}{fold(ev, StartQuest("q"), JoinQuest("ann"))!!.members}:${'$'}{fold(ev, StartQuest("q"), EndQuest)}"
            }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("[ann]:null", r.scenario())
    }

    /** ADAPT: a nested projection gets a top-level `HostTests_NestedProjectionEvolver`. */
    @Test
    fun partial_projection_nested_inside_parent_class_merges_correctly() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            data class Bumped(val n: Int)
            class Counted(var n: Int = 0)
            class HostTests { class NestedProjection : SingleStreamProjection<Counted, UUID, Any>() { fun apply(e: Bumped, c: Counted) { c.n += e.n } } }
            fun scenario() = fold(Evolvers.forProjection<Counted>(HostTests.NestedProjection()), Bumped(1), Bumped(2))!!.n.toString()
        """))
        assertTrue(r.ok, r.messages)
        assertNotNull(r.generated["HostTests_NestedProjectionEvolver.kt"], r.generated.keys.toString())
        assertEquals("3", r.scenario())
    }

    /** ADAPT: the Snapshot<T>() call site is replaced by @Aggregate. */
    @Test
    fun emits_self_aggregating_evolver_via_snapshot_call_site() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            data class Started(val at: Int)
            data class Bumped(val n: Int)
            @Aggregate
            class Counter(var n: Int) {
                fun apply(e: Bumped) { n += e.n }
                companion object { fun create(e: Started) = Counter(e.at) }
            }
            fun scenario() = fold(Evolvers.forAggregate(Counter::class.java), Started(10), Bumped(1))!!.n.toString()
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("11", r.scenario())
    }

    @Test
    fun discovers_inherited_apply_create_and_id_on_self_aggregating_type() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            data class Started(val at: Int)
            data class Bumped(val n: Int)
            abstract class CounterBase { var id: UUID? = null; var n = 0; fun apply(e: Bumped) { n += e.n } }
            class Counter : CounterBase() { companion object { fun create(e: Started) = Counter().also { it.n = e.at } } }
            fun scenario(): String { val ev = Evolvers.forAggregate(Counter::class.java); return "${'$'}{fold(ev, Started(5), Bumped(2))!!.n}:${'$'}{handled(ev)}" }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("7:Bumped,Started", r.scenario())
    }

    @Test
    fun inherited_apply_is_shadowed_by_derived_override_with_same_signature() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            data class Bumped(val n: Int)
            open class BaseCounter { var id: UUID? = null; var log = ""; open fun apply(e: Bumped) { log += "base" } }
            class DerivedCounter : BaseCounter() { override fun apply(e: Bumped) { log += "derived" } }
            fun scenario() = fold(Evolvers.forAggregate(DerivedCounter::class.java), Bumped(1))!!.log
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("derived", r.scenario())
    }

    @Test
    fun event_constructor_becomes_implicit_create() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            data class CreatedEvent(val name: String)
            data class UpdatedEvent(val name: String)
            class CtorAggregate(e: CreatedEvent) { var id: UUID? = null; var name = e.name; fun apply(e: UpdatedEvent) { name = e.name } }
            fun scenario(): String { val ev = Evolvers.forAggregate(CtorAggregate::class.java); return "${'$'}{fold(ev, CreatedEvent("a"), UpdatedEvent("b"))!!.name}:${'$'}{handled(ev)}" }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("b:CreatedEvent,UpdatedEvent", r.scenario())
    }

    /** ADAPT: C# record with static Create/Apply → data class with companion functions, aggregate as the 2nd parameter. */
    @Test
    fun self_aggregating_record_emits_evolver_from_its_own_declaration_without_partial() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            data class Created(val at: Int)
            data class Incremented(val by: Int)
            data class MyType(val id: UUID, val count: Int) {
                companion object {
                    fun create(e: EventEnvelope<Created>) = MyType(e.streamId(), e.data().at)
                    fun apply(e: Incremented, current: MyType) = current.copy(count = current.count + e.by)
                }
            }
            fun scenario() = fold(Evolvers.forAggregate(MyType::class.java), Created(1), Incremented(2))!!.count.toString()
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("3", r.scenario())
    }

    /** ADAPT: #pragma warning disable CS0612/CS0618 → @file:Suppress("DEPRECATION"), proven with warnings as errors. */
    @Test
    fun generated_evolver_suppresses_obsolete_warnings_for_obsolete_events() {
        val r = Harness.run(kotlin("""
            package t
            import java.util.UUID
            @Deprecated("old") data class OldEvent(val n: Int)
            data class NewEvent(val n: Int)
            class Agg { var id: UUID? = null; var n = 0
                @Suppress("DEPRECATION") fun apply(e: OldEvent) { n += e.n }
                fun apply(e: NewEvent) { n += e.n } }
        """), warningsAsErrors = true)
        assertTrue(r.ok, r.messages)
        assertTrue(r.generatedFor("Agg")!!.contains("\"DEPRECATION\""))
    }

    /**
     * ADAPT: no parameterless constructor. .NET builds an uninitialized object; the JVM compiles, and an apply-only
     * event arriving before any create fails at runtime, naming the event, instead of applying to a half-built object.
     */
    @Test
    fun apply_returning_aggregate_without_parameterless_ctor_compiles_null_snapshot_case() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            data class CartCreated(val owner: String)
            data class ItemAdded(val sku: String)
            data class Cart(val id: UUID, val items: List<String> = emptyList()) { fun apply(e: ItemAdded): Cart = copy(items = items + e.sku) }
            class CartProjection : SingleStreamProjection<Cart, UUID, Any>() { fun create(e: EventEnvelope<CartCreated>) = Cart(e.streamId()) }
            fun scenario(): String {
                val ev = Evolvers.forProjection<Cart>(CartProjection())
                val ok = fold(ev, CartCreated("x"), ItemAdded("a"))!!.items
                val bad = runCatching { fold(ev, ItemAdded("a")) }.exceptionOrNull()
                return "${'$'}ok:${'$'}{bad?.javaClass?.simpleName}:${'$'}{bad?.message}"
            }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("[a]:IllegalStateException:t.ItemAdded arrived before any event that creates Cart", r.scenario())
    }

    @Test
    fun di_activated_apply_returning_aggregate_without_parameterless_ctor_compiles_null_snapshot_case() {
        val r = Harness.run(kotlin("""
            package t
            import critterstack.projections.*
            import critterstack.events.*
            import java.util.UUID
            interface CartPricing { fun price(sku: String): Int }
            data class CartCreated(val owner: String)
            data class ItemAdded(val sku: String)
            data class Cart(val id: UUID, val total: Int = 0)
            class CartProjection(private val pricing: CartPricing) : SingleStreamProjection<Cart, UUID, Any>() {
                fun create(e: EventEnvelope<CartCreated>) = Cart(e.streamId())
                fun apply(e: ItemAdded, c: Cart) = c.copy(total = c.total + pricing.price(e.sku))
            }
            fun scenario() = fold(Evolvers.forProjection<Cart>(CartProjection(object : CartPricing { override fun price(sku: String) = 7 })), CartCreated("x"), ItemAdded("a"), ItemAdded("b"))!!.total.toString()
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.generatedFor("CartProjection")!!.contains("(private val projection: t.CartProjection)"))
        assertEquals("14", r.scenario())
    }
}
