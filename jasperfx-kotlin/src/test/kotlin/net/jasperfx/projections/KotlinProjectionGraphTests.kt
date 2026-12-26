package net.jasperfx.projections

import java.util.UUID
import net.jasperfx.events.Event
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.EventRegistry
import net.jasperfx.events.MessageSink
import net.jasperfx.events.StorageOperations
import net.jasperfx.events.StreamAction
import net.jasperfx.events.daemon.ProjectionStorage
import net.jasperfx.projections.composite.CompositeProjection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * Issue #29: event projections, a composite and the projection graph from Kotlin. An event projection's handlers
 * are registered by event class in the constructor; a `when` over the event's data is the one-method form.
 */
class KotlinProjectionGraphTests {
    data class OrderPlaced(val orderId: UUID, val amount: Double)

    data class OrderCancelled(val orderId: UUID)

    data class OrderLine(val orderId: UUID, val amount: Double)

    class OrderTotal {
        var id: UUID? = null
        var total: Double = 0.0
    }

    class Session : StorageOperations {
        val stored = mutableListOf<Any>()

        override fun <S : Any?, ID : Any?> fetchProjectionStorage(documentType: Class<S>, tenantId: String?): ProjectionStorage<S, ID> =
            throw UnsupportedOperationException()

        override fun enableSideEffectsOnInlineProjections() = false

        override fun messageSink(): MessageSink = throw UnsupportedOperationException()

        override fun <T : Any?> load(type: Class<T>, id: Any?): T? = null

        override fun close() {}
    }

    abstract class EventProjection : EventProjectionBase<Session>(Session::class.java) {
        override fun storeEntity(operations: Session, entity: Any) {
            operations.stored += entity
        }
    }

    class OrderLines : EventProjection() {
        init {
            name("OrderLines")
            create(OrderPlaced::class.java, OrderLine::class.java) { OrderLine(it.orderId, it.amount) }
            project(OrderCancelled::class.java) { e, session -> session.stored += "cancelled ${e.orderId}" }
        }
    }

    class Audit : EventProjection() {
        init {
            name("Audit")
        }

        override fun apply(operations: Session, event: EventEnvelope<*>) {
            when (val data = event.data()) {
                is OrderPlaced -> operations.stored += "placed ${data.orderId}"
                is OrderCancelled -> operations.stored += "cancelled ${data.orderId}"
            }
        }
    }

    class OrderTotals : MultiStreamProjection<OrderTotal, UUID>() {
        init {
            identity<OrderPlaced, UUID> { it.orderId }
        }

        override fun evolve(snapshot: OrderTotal?, id: UUID, event: EventEnvelope<*>): OrderTotal {
            val total = snapshot ?: OrderTotal()
            (event.data() as? OrderPlaced)?.let { total.total += it.amount }
            return total
        }
    }

    class Projections : ProjectionGraph(EventRegistry(), "kotlin") {
        override fun onAddProjection(projection: Any) {}
    }

    @Test
    fun `an event projection is written as handlers or as one method`() {
        val order = UUID.randomUUID()
        val stream = listOf(StreamAction.start(order, Event.of(OrderPlaced(order, 4.0)), Event.of(OrderCancelled(order))))

        val handlers = Session()
        OrderLines().also { it.assembleAndAssertValidity() }.buildForInline().apply(handlers, stream)
        assertEquals(listOf(OrderLine(order, 4.0), "cancelled $order"), handlers.stored)

        val oneMethod = Session()
        Audit().also { it.assembleAndAssertValidity() }.buildForInline().apply(oneMethod, stream)
        assertEquals(listOf("placed $order", "cancelled $order"), oneMethod.stored)
    }

    @Test
    fun `a graph registers sources, lambdas and a composite`() {
        val composite = CompositeProjection("Orders").apply {
            add(OrderTotals())
            add(OrderLines(), 2)
        }
        val projections = Projections().apply {
            add(composite, ProjectionLifecycle.ASYNC)
            add(Audit(), ProjectionLifecycle.ASYNC) { it.batchSize(100) }
            addProjection({ _, _ -> }, ProjectionLifecycle.ASYNC, "Lambda", null)
            assertValidity(Unit)
        }

        assertEquals(
            listOf("Orders:All", "OrderTotal:All", "OrderLines:All", "Audit:All", "Lambda:All"),
            projections.registeredShardNames(true).map { it.identity() },
        )
        assertEquals(100, projections.tryFindAsyncShard("Audit:All")!!.options().batchSize())
        assertEquals(listOf(OrderTotal::class.java, OrderLine::class.java), ProjectionTeardownPlan.of(composite).documentTypes())
    }

    @Test
    fun `two projections of one name are refused when the store is built`() {
        val projections = Projections().apply {
            add(Audit(), ProjectionLifecycle.ASYNC)
            add(Audit(), ProjectionLifecycle.INLINE)
        }

        assertThrows(DuplicateSubscriptionNamesException::class.java) { projections.assertValidity(Unit) }
    }
}
