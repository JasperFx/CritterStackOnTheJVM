package net.jasperfx.events.upcasting;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.EventTypeNames;
import org.junit.jupiter.api.Test;

/** {@code UpcastingRegistryTests} in EventTests/Upcasting/upcasting_contract_tests.cs (JasperFx v3.38.1). */
class UpcastingRegistryTests {
    private final UpcastingRegistry theRegistry = new UpcastingRegistry();
    private static final String theOldName = EventTypeNames.forType(CartOpenedV1.class);

    @Test
    void starts_empty() {
        assertFalse(theRegistry.hasAny());
        assertNull(theRegistry.findTransformation(theOldName));
        assertFalse(theRegistry.isUpcastSource(theOldName));
    }

    @Test
    void registers_a_typed_upcast_under_the_old_types_name() {
        theRegistry.upcast(CartOpenedV1.class, CartOpenedV2.class, old -> new CartOpenedV2(old.cartId(), old.clientId(), "Opened"));

        assertTrue(theRegistry.hasAny());
        assertTrue(theRegistry.isUpcastSource(theOldName));
        var transformation = theRegistry.findTransformation(theOldName);
        assertNotNull(transformation);
        assertEquals(CartOpenedV2.class, transformation.eventType());
    }

    @Test
    void registration_is_last_wins_per_event_type_name() {
        theRegistry.upcast("cart_opened", CartOpenedV1.class, CartOpenedV2.class,
            old -> new CartOpenedV2(old.cartId(), old.clientId(), "First"));
        theRegistry.upcast("cart_opened", CartOpenedV1.class, CartOpenedV2.class,
            old -> new CartOpenedV2(old.cartId(), old.clientId(), "Second"));

        var transformation = theRegistry.findTransformation("cart_opened");
        assertNotNull(transformation);

        var payload = new StubUpcastPayload(new CartOpenedV1(UUID.randomUUID(), UUID.randomUUID()));
        assertEquals("Second", assertInstanceOf(CartOpenedV2.class, transformation.upcast(payload)).status());

        // both stay visible, for a store that registers the target types ahead
        assertEquals(2, theRegistry.allTransformations().size());
    }

    @Test
    void registers_class_based_upcasters() {
        // JasperFx's Upcast<TUpcaster>() makes the instance from the type; here the caller makes it
        theRegistry.upcast(new ClassBasedUpcasterTests.CartOpenedUpcaster());

        assertTrue(theRegistry.isUpcastSource(theOldName));
        var transformation = theRegistry.findTransformation(theOldName);
        assertNotNull(transformation);
        assertEquals(CartOpenedV2.class, transformation.eventType());
    }

    @Test
    void registers_upcaster_instances() {
        theRegistry.upcast(new ClassBasedUpcasterTests.RawJsonCartOpenedUpcaster());

        assertTrue(theRegistry.isUpcastSource("cart_opened_v1"));
    }

    @Test
    void raw_json_registration_defaults_to_the_new_types_name() {
        theRegistry.upcastJson(CartOpenedV2.class, json -> new CartOpenedV2(
            StubUpcastPayload.guid(json, "CartId"), StubUpcastPayload.guid(json, "ClientId"), "Opened"));

        assertTrue(theRegistry.isUpcastSource(EventTypeNames.forType(CartOpenedV2.class)));
    }

    @Test
    void the_shared_event_registry_exposes_an_upcasting_registry() {
        var registry = new EventRegistry();

        assertNotNull(registry.upcasters());
        assertSame(registry.upcasters(), registry.upcasters());
    }

    /** JVM only: each event registry has its own upcasts, as each store has its own registry. */
    @Test
    void two_event_registries_share_no_upcasts() {
        var one = new EventRegistry();
        one.upcasters().upcast(CartOpenedV1.class, CartOpenedV2.class, old -> new CartOpenedV2(old.cartId(), old.clientId(), "Opened"));

        assertFalse(new EventRegistry().upcasters().hasAny());
    }
}
