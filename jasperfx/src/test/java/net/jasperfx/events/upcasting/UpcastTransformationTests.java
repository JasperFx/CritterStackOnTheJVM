package net.jasperfx.events.upcasting;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import net.jasperfx.events.EventTypeNames;
import org.junit.jupiter.api.Test;

/**
 * {@code UpcastTransformationTests} in EventTests/Upcasting/upcasting_contract_tests.cs (JasperFx v3.38.1).
 *
 * <p>Not here, with the forms they test: the five facts about an asynchronous-only transformation and the
 * asynchronous accessor ({@code typed_transformation_uses_the_async_accessor_on_the_async_path},
 * {@code async_only_typed_transformation_throws_on_the_sync_path},
 * {@code async_only_typed_transformation_works_on_the_async_path},
 * {@code async_only_raw_json_transformation_throws_on_the_sync_path},
 * {@code async_only_raw_json_transformation_works_on_the_async_path}). The store reads on the caller's thread,
 * so an upcast has one form.
 */
class UpcastTransformationTests {
    private static final UUID theCartId = UUID.randomUUID();
    private static final UUID theClientId = UUID.randomUUID();

    private static StubUpcastPayload aV1Payload() {
        return new StubUpcastPayload(new CartOpenedV1(theCartId, theClientId));
    }

    @Test
    void typed_transformation_claims_the_old_types_conventional_event_type_name() {
        var transformation = UpcastTransformation.of(CartOpenedV1.class, CartOpenedV2.class,
            old -> new CartOpenedV2(old.cartId(), old.clientId(), "Opened"));

        assertEquals(EventTypeNames.forType(CartOpenedV1.class), transformation.eventTypeName());
        assertEquals(CartOpenedV2.class, transformation.eventType());
    }

    @Test
    void typed_transformation_honors_an_explicit_event_type_name() {
        var transformation = UpcastTransformation.of(CartOpenedV1.class, CartOpenedV2.class,
            old -> new CartOpenedV2(old.cartId(), old.clientId(), "Opened"), "cart_opened_v1");

        assertEquals("cart_opened_v1", transformation.eventTypeName());
    }

    @Test
    void typed_transformation_upcasts_through_the_sync_path() {
        var transformation = UpcastTransformation.of(CartOpenedV1.class, CartOpenedV2.class,
            old -> new CartOpenedV2(old.cartId(), old.clientId(), "Opened"));

        var payload = aV1Payload();
        var upcast = assertInstanceOf(CartOpenedV2.class, transformation.upcast(payload));

        assertEquals(theCartId, upcast.cartId());
        assertEquals(theClientId, upcast.clientId());
        assertEquals("Opened", upcast.status());
        assertEquals(1, payload.typedReads);
        assertEquals(0, payload.jsonReads);
    }

    @Test
    void raw_json_transformation_defaults_to_the_new_types_event_type_name() {
        var transformation = UpcastTransformation.fromJson(CartOpenedV2.class,
            json -> new CartOpenedV2(StubUpcastPayload.guid(json, "CartId"), StubUpcastPayload.guid(json, "ClientId"), "Opened"));

        // the same name over an older shape of the JSON
        assertEquals(EventTypeNames.forType(CartOpenedV2.class), transformation.eventTypeName());
    }

    @Test
    void raw_json_transformation_upcasts_from_the_stored_json() {
        var transformation = UpcastTransformation.fromJson(CartOpenedV2.class,
            json -> new CartOpenedV2(StubUpcastPayload.guid(json, "CartId"), StubUpcastPayload.guid(json, "ClientId"), "Opened"),
            "cart_opened_v1");

        var payload = aV1Payload();
        var upcast = assertInstanceOf(CartOpenedV2.class, transformation.upcast(payload));

        assertEquals(theCartId, upcast.cartId());
        assertEquals(theClientId, upcast.clientId());
        assertEquals(1, payload.jsonReads);
        assertEquals(0, payload.typedReads);
    }
}
