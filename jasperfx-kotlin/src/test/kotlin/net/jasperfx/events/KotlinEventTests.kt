package net.jasperfx.events

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.util.UUID

@JvmInline value class ShipmentId(val value: UUID)

@JvmInline value class CartKey(val value: String)

data class ItemAdded(val sku: String)

/** The Kotlin conveniences, and Kotlin value classes as strong-typed ids. */
class KotlinEventTests {
    @Test
    fun as_event() {
        val a = ItemAdded("x")
        val e = a.asEvent()
        assertSame(a, e.data())
        assertEquals("t1", a.asEvent("t1").tenantId())
    }

    @Test
    fun event_type_name_is_the_classic_alias() {
        assertEquals("item_added", eventTypeName<ItemAdded>())
    }

    @Test
    fun a_value_class_over_a_uuid_is_an_identity() {
        val e = ItemAdded("x").asEvent().streamId(UUID.randomUUID())
        assertEquals(e.streamId(), e.identity<ShipmentId>().value)
    }

    @Test
    fun a_value_class_over_a_string_is_an_identity() {
        val e = ItemAdded("x").asEvent().streamKey("cart-1")
        assertEquals("cart-1", e.identity<CartKey>().value)
    }

    @Test
    fun map_event_type_by_reified_type() {
        val registry = EventRegistry()
        registry.mapEventType<ItemAdded>("cart_item_added")
        assertEquals("cart_item_added", registry.buildEvent(ItemAdded("x")).eventTypeName())
    }
}
