package net.jasperfx.projections.flattened

import java.util.UUID
import net.jasperfx.events.Event
import net.jasperfx.events.StreamIdentity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Issue #29: a flat table projection declared in Kotlin, with the event class read from the type argument. */
class KotlinFlatTableProjectionTests {
    data class OrderPlaced(val orderId: UUID, val customerName: String, val amount: Int)

    data class LineAdded(val orderId: UUID, val amount: Int)

    data class OrderCancelled(val orderId: UUID)

    class OrderTotals : FlatTableProjection("order_totals", SchemaNameSource.DOCUMENT_SCHEMA) {
        init {
            table().addColumn("id", UUID::class.java).asPrimaryKey()
            project<OrderPlaced> { map ->
                map.map("customerName")
                map.map("amount")
                map.setValue("status", "open")
            }
            project<LineAdded>("orderId") { map ->
                map.incrementBy("amount")
                map.increment("lines")
                map.map("last_amount") { it.amount.toLong() }
            }
            delete<OrderCancelled>("orderId")
        }
    }

    @Test
    fun `the columns and the functions are named as Marten names them`() {
        val projection = OrderTotals()
        projection.assembleAndAssertValidity()

        assertEquals(
            listOf("id", "customer_name", "amount", "status", "lines", "last_amount"),
            projection.table().columns().map { it.name() },
        )
        assertEquals(
            listOf(
                "mt_upsert_order_totals_kotlinflattableprojectiontests_orderplaced",
                "mt_upsert_order_totals_kotlinflattableprojectiontests_lineadded",
            ),
            projection.handlers().filterIsInstance<StatementMap<*>>().map { it.functionName() },
        )
        assertEquals(Long::class.javaObjectType, projection.table().columnFor("last_amount").valueType())
    }

    @Test
    fun `each event is a statement with its values in order`() {
        val projection = OrderTotals()
        projection.configureForStore("sales", "events", StreamIdentity.AS_GUID)
        val order = UUID.randomUUID()

        assertEquals(
            FlatTableStatement.Upsert(
                "mt_upsert_order_totals_kotlinflattableprojectiontests_orderplaced", listOf(order, "Ada", 30)),
            projection.statementFor(Event.of(OrderPlaced(order, "Ada", 30)).streamId(order)),
        )
        assertEquals(
            FlatTableStatement.Upsert(
                "mt_upsert_order_totals_kotlinflattableprojectiontests_lineadded", listOf(order, 5, 5L)),
            projection.statementFor(Event.of(LineAdded(order, 5))),
        )
        assertEquals(
            FlatTableStatement.Delete("id", order),
            projection.statementFor(Event.of(OrderCancelled(order))),
        )
        assertEquals("sales.order_totals", projection.table().qualifiedName())
    }
}
