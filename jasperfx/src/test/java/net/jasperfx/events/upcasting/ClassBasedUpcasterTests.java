package net.jasperfx.events.upcasting;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import net.jasperfx.events.EventTypeNames;
import org.junit.jupiter.api.Test;

/**
 * {@code ClassBasedUpcasterTests} in EventTests/Upcasting/upcasting_contract_tests.cs (JasperFx v3.38.1).
 * {@code async_only_upcaster_throws_sync_and_works_async} is not here: an upcast has one form.
 */
class ClassBasedUpcasterTests {
    static class CartOpenedUpcaster extends TypedEventUpcaster<CartOpenedV1, CartOpenedV2> {
        CartOpenedUpcaster() {
            super(CartOpenedV1.class, CartOpenedV2.class);
        }

        @Override
        protected CartOpenedV2 upcast(CartOpenedV1 oldEvent) {
            return new CartOpenedV2(oldEvent.cartId(), oldEvent.clientId(), "Opened");
        }
    }

    static class RawJsonCartOpenedUpcaster extends JsonEventUpcaster<CartOpenedV2> {
        RawJsonCartOpenedUpcaster() {
            super(CartOpenedV2.class);
        }

        @Override
        public String eventTypeName() { return "cart_opened_v1"; }

        @Override
        protected CartOpenedV2 upcast(String json) {
            return new CartOpenedV2(StubUpcastPayload.guid(json, "CartId"), StubUpcastPayload.guid(json, "ClientId"), "Opened");
        }
    }

    private static final UUID theCartId = UUID.randomUUID();

    private static StubUpcastPayload aV1Payload() {
        return new StubUpcastPayload(new CartOpenedV1(theCartId, UUID.randomUUID()));
    }

    @Test
    void typed_upcaster_uses_the_old_types_conventional_name_and_the_new_clr_type() {
        var upcaster = new CartOpenedUpcaster();

        assertEquals(EventTypeNames.forType(CartOpenedV1.class), upcaster.eventTypeName());
        assertEquals(CartOpenedV2.class, upcaster.eventType());
    }

    @Test
    void typed_upcaster_transforms_in_both_paths() {
        // one path here
        var upcaster = new CartOpenedUpcaster();

        assertEquals(theCartId, assertInstanceOf(CartOpenedV2.class, upcaster.upcast(aV1Payload())).cartId());
    }

    @Test
    void raw_json_upcaster_transforms_from_the_stored_json() {
        var upcaster = new RawJsonCartOpenedUpcaster();

        assertEquals("cart_opened_v1", upcaster.eventTypeName());
        assertEquals(theCartId, assertInstanceOf(CartOpenedV2.class, upcaster.upcast(aV1Payload())).cartId());
    }

    /** JVM only: without an override, a JSON upcaster takes the new type's own name. */
    @Test
    void raw_json_upcaster_defaults_to_the_new_types_name() {
        var upcaster = new JsonEventUpcaster<CartOpenedV2>(CartOpenedV2.class) {
            @Override
            protected CartOpenedV2 upcast(String json) {
                return new CartOpenedV2(theCartId, theCartId, "Opened");
            }
        };

        assertEquals(EventTypeNames.forType(CartOpenedV2.class), upcaster.eventTypeName());
    }
}
