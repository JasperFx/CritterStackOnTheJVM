package net.jasperfx.projections.ksp

import net.jasperfx.projections.ksp.Harness.kotlin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Port of ShouldDeleteCompositionTests (#652). */
class ShouldDeleteCompositionTests {
    private val fixture = """
        package t
        import net.jasperfx.projections.*
        import net.jasperfx.events.*
        import java.util.UUID
        data class MyEvent(val n: Int)
        data class CreateEvent(val n: Int)
        class SelfAgg(var n: Int = 0) { var id: UUID? = null; fun apply(e: MyEvent) { n += e.n } }
    """

    @Test
    fun should_delete_and_apply_for_the_same_event_type_compiles() {
        val r = Harness.run(kotlin(fixture + """
            class P : SingleStreamProjection<SelfAgg, UUID, Any>() { fun shouldDelete(e: MyEvent) = false }
            fun scenario() = fold(Evolvers.forProjection<SelfAgg>(P()), MyEvent(2), MyEvent(3))!!.n.toString()
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty(), r.diagnostics.toString())
        assertEquals("5", r.scenario())
    }

    @Test
    fun should_delete_predicate_that_returns_false_still_applies_the_event() {
        val r = Harness.run(kotlin("""
            package t
            import net.jasperfx.projections.*
            import net.jasperfx.events.*
            import java.util.UUID
            data class MyEvent(val n: Int)
            class Agg { var id: UUID? = null; var n = 0; fun apply(e: MyEvent) { n += e.n }; fun shouldDelete(e: MyEvent) = e.n < 0 }
            fun scenario(): String { val ev = Evolvers.forAggregate(Agg::class.java); return "${'$'}{fold(ev, MyEvent(2), MyEvent(3))!!.n}:${'$'}{fold(ev, MyEvent(2), MyEvent(-1))}" }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("5:null", r.scenario())
    }

    /** ADAPT: DeleteEvent<MyEvent>() in the constructor body → @DeleteOn(MyEvent::class). */
    @Test
    fun constructor_delete_event_registration_suppresses_apply_for_that_type() {
        val r = Harness.run(kotlin(fixture + """
            @DeleteOn(MyEvent::class)
            class P : SingleStreamProjection<SelfAgg, UUID, Any>() { fun create(e: CreateEvent) = SelfAgg(e.n) }
            fun scenario() = "${'$'}{fold(Evolvers.forProjection<SelfAgg>(P()), CreateEvent(1), MyEvent(2))}"
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("null", r.scenario())
    }

    @Test
    fun should_delete_and_create_for_the_same_event_type_compiles() {
        val r = Harness.run(kotlin(fixture + """
            class P : SingleStreamProjection<SelfAgg, UUID, Any>() { fun shouldDelete(e: CreateEvent) = false; fun create(e: CreateEvent) = SelfAgg(e.n) }
            fun scenario() = fold(Evolvers.forProjection<SelfAgg>(P()), CreateEvent(4), MyEvent(1))!!.n.toString()
        """))
        assertTrue(r.ok, r.messages)
        assertEquals("5", r.scenario())
    }
}

/** Port of EventConstructorWithShouldDeleteTests (#733). */
class EventConstructorWithShouldDeleteTests {
    private fun fixture(withShouldDelete: Boolean) = kotlin("""
        package t
        import net.jasperfx.projections.*
        import net.jasperfx.events.*
        import java.util.UUID
        data class Created(val tag: String)
        data class TagAdded(val tag: String)
        object Deleted
        class TempGuidAggregate(e: Created) { var id: UUID? = null; val tags = arrayListOf(e.tag)
            fun apply(e: TagAdded) { tags += e.tag }
            ${if (withShouldDelete) "fun shouldDelete(e: Deleted) = true" else ""} }
        fun scenario(): String { val ev = Evolvers.forAggregate(TempGuidAggregate::class.java); return fold(ev, Created("a"), TagAdded("b"))!!.tags.joinToString() + "|" + handled(ev) }
    """)

    @Test
    fun event_constructor_create_is_dispatched_alongside_should_delete() {
        val r = Harness.run(fixture(true))
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty(), r.diagnostics.toString())
        assertTrue(r.scenario().startsWith("a, b|"))
    }

    @Test
    fun event_constructor_type_is_listed_in_event_types() {
        assertEquals("a, b|Created,Deleted,TagAdded", Harness.run(fixture(true)).scenario())
    }

    @Test
    fun event_constructor_type_is_listed_in_event_types_without_should_delete() {
        assertEquals("a, b|Created,TagAdded", Harness.run(fixture(false)).scenario())
    }
}
