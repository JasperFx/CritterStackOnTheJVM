package critterstack.projections.ksp

import critterstack.events.EventEnvelope

import critterstack.projections.ksp.Harness.kotlin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Port of NonPublicHandlerDiagnosticTests (JFXEVT009). JVM decision: Kotlin `internal` and Java package-private
 * handlers ARE callable from the generated evolver (same module, same package), so they are dispatched, not reported;
 * only `private` and `protected` are. C#'s combined `protected internal` / `private protected` have no JVM form.
 */
class NonPublicHandlerDiagnosticTests {
    private val events = """
        package t
        import critterstack.projections.*
        import critterstack.events.*
        import java.util.UUID
        data class OrderPlaced(val by: String)
        data class OrderShipped(val at: Long)
        object OrderCancelled
    """

    @Test
    fun a_private_apply_beside_public_ones_on_a_self_aggregate_is_reported() {
        val src = events + """
            class OrderSummary { var id: UUID? = null; var s = ""
                fun apply(e: OrderPlaced) { s += "placed" }
                private fun apply(e: OrderShipped) { s += "shipped" } }
            fun scenario() = fold(Evolvers.forAggregate(OrderSummary::class.java), OrderPlaced("x"), OrderShipped(1))!!.s
        """
        val r = Harness.run(kotlin(src))
        assertTrue(r.ok, r.messages)
        val w = r.warnings("JFXEVT009").single()
        val file = src.trimIndent() // as kctfork writes it
        val line = file.substring(0, file.indexOf("private fun apply(e: OrderShipped)")).count { it == '\n' } + 1
        assertTrue(w.contains("'OrderSummary.apply(OrderShipped)' looks like a projection handler but is not public, so it will not be called. Make it public, or rename it if it is not a handler."), w)
        assertTrue(w.contains("Subject.kt:$line:"), "located on the method (line $line): $w")
        assertEquals("placed", r.scenario())
    }

    @ParameterizedTest
    @ValueSource(strings = ["private", "protected"])
    fun every_non_public_accessibility_is_reported(modifier: String) {
        val r = Harness.run(kotlin(events + """
            open class OrderSummary { var id: UUID? = null
                fun apply(e: OrderPlaced) {}
                $modifier fun apply(e: OrderShipped) {} }
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.warnings("JFXEVT009").single().contains("OrderSummary.apply(OrderShipped)"))
    }

    /** ADAPT: `internal` is callable from the generated evolver in the same module: dispatched, not reported. */
    @Test
    fun every_non_public_accessibility_is_reported_internal_is_callable_on_the_jvm() {
        val r = Harness.run(kotlin(events + """
            class OrderSummary { var id: UUID? = null; var s = ""
                fun apply(e: OrderPlaced) { s += "placed" }
                internal fun apply(e: OrderShipped) { s += "shipped" } }
            fun scenario() = fold(Evolvers.forAggregate(OrderSummary::class.java), OrderPlaced("x"), OrderShipped(1))!!.s
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.warnings("JFXEVT009").isEmpty())
        assertEquals("placedshipped", r.scenario())
    }

    @Test
    fun non_public_create_and_should_delete_are_reported() {
        val r = Harness.run(kotlin(events + """
            open class OrderSummary { var id: UUID? = null
                fun apply(e: OrderShipped) {}
                protected fun shouldDelete(e: OrderCancelled) = true
                companion object { private fun create(e: OrderPlaced) = OrderSummary() } }
        """))
        assertTrue(r.ok, r.messages)
        val w = r.warnings("JFXEVT009")
        assertEquals(2, w.size, w.toString())
        assertTrue(w.any { "'OrderSummary.create(OrderPlaced)'" in it }); assertTrue(w.any { "'OrderSummary.shouldDelete(OrderCancelled)'" in it })
    }

    @Test
    fun handler_shapes_with_session_and_ievent_parameters_are_reported() {
        val r = Harness.run(kotlin(events + """
            class OrderSummary { var id: UUID? = null
                fun apply(e: OrderPlaced) {}
                private suspend fun apply(e: EventEnvelope<OrderShipped>, s: ProjectionSession) {} }
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.warnings("JFXEVT009").single().contains("apply(EventEnvelope, ProjectionSession)"))
    }

    @Test
    fun a_non_public_method_that_is_not_a_handler_shape_is_not_reported() {
        val r = Harness.run(kotlin(events + """
            class OrderSummary { var id: UUID? = null
                fun apply(e: OrderPlaced) {}
                private fun apply(e: OrderShipped, retries: Int) {}
                private fun shouldDelete(e: OrderCancelled) {}
                private fun apply() {} }
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty(), r.diagnostics.toString())
    }

    @Test
    fun a_non_public_method_marked_jasperfx_ignore_is_not_reported() {
        val r = Harness.run(kotlin(events + """
            class OrderSummary { var id: UUID? = null
                fun apply(e: OrderPlaced) {}
                @Ignore private fun apply(e: OrderShipped) {} }
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.warnings("JFXEVT009").isEmpty())
    }

    @Test
    fun a_type_whose_only_handlers_are_non_public_and_nothing_names_it_is_not_reported() {
        val r = Harness.run(kotlin(events + """
            class Order { var id: UUID? = null; private fun apply(e: OrderShipped) {}; fun ship() = apply(OrderShipped(1)) }
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.warnings("JFXEVT009").isEmpty()); assertNull(r.generatedFor("Order"))
    }

    /** ADAPT: the Snapshot<Order>() call site → @Aggregate. Each non-public handler is reported, and nothing is generated. */
    @Test
    fun a_type_whose_only_handlers_are_non_public_is_reported_when_a_snapshot_call_names_it() {
        val r = Harness.run(kotlin(events + """
            @Aggregate class Order { var id: UUID? = null; private fun apply(e: OrderPlaced) {}; private fun apply(e: OrderShipped) {} }
        """))
        assertEquals(2, r.warnings("JFXEVT009").size, r.diagnostics.toString())
        assertEquals(1, r.errors("JFXEVT007").size) // and the JVM says why nothing is generated
        assertNull(r.generatedFor("Order"))
    }

    @Test
    fun a_projection_whose_only_handlers_are_non_public_is_reported() {
        val r = Harness.run(kotlin(events + """
            class OrderSummary(var n: Int = 0)
            open class OrderSummaryProjection : SingleStreamProjection<OrderSummary, UUID, Any>() {
                private fun apply(view: OrderSummary, e: OrderPlaced) {}
                protected fun create(e: OrderShipped) = OrderSummary() }
        """))
        val w = r.warnings("JFXEVT009")
        assertEquals(2, w.size, w.toString())
        assertTrue(w.any { "'OrderSummaryProjection.apply(OrderSummary, OrderPlaced)'" in it }); assertTrue(w.any { "'OrderSummaryProjection.create(OrderShipped)'" in it })
        assertNull(r.generatedFor("OrderSummaryProjection"))
    }

    @Test
    fun a_non_public_apply_on_the_aggregate_of_a_projection_is_reported_once() {
        val r = Harness.run(kotlin(events + """
            class OrderSummary { var id: UUID? = null; fun apply(e: OrderShipped) {}; private fun apply(e: OrderPlaced) {} }
            class OrderSummaryProjection : SingleStreamProjection<OrderSummary, UUID, Any>() { fun apply(view: OrderSummary, e: OrderCancelled) {} }
        """))
        assertTrue(r.ok, r.messages)
        assertEquals(1, r.warnings("JFXEVT009").size, r.diagnostics.toString())
        assertTrue(r.warnings("JFXEVT009").single().contains("'OrderSummary.apply(OrderPlaced)'"))
    }

    @Test
    fun a_projection_with_its_own_dispatch_override_is_not_reported() {
        val r = Harness.run(kotlin(events + """
            class OrderSummary(var n: Int = 0)
            class OrderSummaryProjection : SingleStreamProjection<OrderSummary, UUID, Any>() {
                override fun evolve(snapshot: OrderSummary?, id: UUID, event: EventEnvelope<out Any>): OrderSummary? = snapshot
                private fun apply(view: OrderSummary, e: OrderPlaced) {} }
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.diagnostics.isEmpty(), r.diagnostics.toString())
    }

    @Test
    fun a_self_aggregate_with_an_evolve_method_is_not_reported() {
        val r = Harness.run(kotlin(events + """
            class OrderSummary { var id: UUID? = null; fun evolve(e: EventEnvelope<*>): OrderSummary = this; private fun apply(e: OrderPlaced) {} }
        """))
        assertTrue(r.ok, r.messages); assertTrue(r.warnings("JFXEVT009").isEmpty(), r.diagnostics.toString())
    }

    @Test
    fun a_non_public_event_constructor_is_reported() {
        val r = Harness.run(kotlin(events + """
            class OrderSummary() { var id: UUID? = null; var s = ""
                private constructor(e: OrderPlaced) : this() { s = e.by }
                fun apply(e: OrderShipped) { s += "shipped" } }
            fun scenario() = fold(Evolvers.forAggregate(OrderSummary::class.java), OrderShipped(1))!!.s
        """))
        assertTrue(r.ok, r.messages)
        assertTrue(r.warnings("JFXEVT009").single().contains("'OrderSummary.OrderSummary(OrderPlaced)' looks like a projection handler but is not public, so it will not be called. Make it public if it should create the aggregate from that event."))
        assertEquals("shipped", r.scenario())
    }

    @Test
    fun constructors_that_are_not_event_constructors_are_not_reported() {
        val r = Harness.run(kotlin(events + """
            data class OrderId(val v: UUID)
            class OrderSummary private constructor() { var id: OrderId? = null
                private constructor(id: OrderId) : this()
                private constructor(s: String) : this()
                private constructor(n: Int) : this()
                protected constructor(other: OrderSummary) : this()
                fun apply(e: OrderShipped) {} }
        """))
        assertTrue(r.warnings("JFXEVT009").isEmpty(), r.diagnostics.toString())
    }
}
