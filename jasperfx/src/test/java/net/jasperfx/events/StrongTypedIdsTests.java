package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * JVM only: {@link StrongTypedIds} stands in for JasperFx's {@code ValueTypeInfo} and
 * {@code StrongTypedIdResolver} where the projection model wraps and unwraps an identity.
 */
class StrongTypedIdsTests {
    record OrderId(UUID value) {}
    record OrderCode(String value) {}
    record Seat(int value) {}
    record Pair(String left, String right) {}

    static final class CustomerKey {
        private final String key;

        private CustomerKey(String key) { this.key = key; }

        public static CustomerKey of(String key) { return new CustomerKey(key); }

        public String value() { return key; }
    }

    static final class TicketNumber {
        private final long number;

        public TicketNumber(long number) { this.number = number; }

        public long getValue() { return number; }
    }

    @Test
    void the_simple_types_are_the_four_an_identity_is_stored_as() {
        assertTrue(StrongTypedIds.isSimple(UUID.class));
        assertTrue(StrongTypedIds.isSimple(String.class));
        assertTrue(StrongTypedIds.isSimple(Integer.class));
        assertTrue(StrongTypedIds.isSimple(int.class));
        assertTrue(StrongTypedIds.isSimple(Long.class));
        assertTrue(StrongTypedIds.isSimple(long.class));
        assertFalse(StrongTypedIds.isSimple(OrderId.class));
        assertFalse(StrongTypedIds.isSimple(java.time.LocalDate.class));
    }

    @Test
    void the_simple_type_of_a_wrapper_is_what_it_wraps() {
        assertEquals(UUID.class, StrongTypedIds.simpleTypeOf(UUID.class));
        assertEquals(Integer.class, StrongTypedIds.simpleTypeOf(int.class));
        assertEquals(UUID.class, StrongTypedIds.simpleTypeOf(OrderId.class));
        assertEquals(String.class, StrongTypedIds.simpleTypeOf(OrderCode.class));
        assertEquals(Integer.class, StrongTypedIds.simpleTypeOf(Seat.class));
        assertEquals(String.class, StrongTypedIds.simpleTypeOf(CustomerKey.class));
        assertEquals(Long.class, StrongTypedIds.simpleTypeOf(TicketNumber.class));

        assertNull(StrongTypedIds.simpleTypeOf(Pair.class), "two components wrap no one value");
        assertNull(StrongTypedIds.simpleTypeOf(java.time.LocalDate.class));
    }

    @Test
    void unwrapping_gives_the_simple_value() {
        var id = UUID.randomUUID();

        assertEquals(id, StrongTypedIds.tryUnwrap(id));
        assertEquals(id, StrongTypedIds.tryUnwrap(new OrderId(id)));
        assertEquals("ABC", StrongTypedIds.tryUnwrap(new OrderCode("ABC")));
        assertEquals(12, StrongTypedIds.tryUnwrap(new Seat(12)));
        assertEquals("k", StrongTypedIds.tryUnwrap(CustomerKey.of("k")));
        assertEquals(7L, StrongTypedIds.tryUnwrap(new TicketNumber(7)));

        assertNull(StrongTypedIds.tryUnwrap(new Pair("a", "b")));
        assertNull(StrongTypedIds.tryUnwrap(null));
    }

    @Test
    void wrapping_builds_the_identifier_from_its_simple_value() {
        var id = UUID.randomUUID();

        assertEquals(id, StrongTypedIds.wrap(UUID.class, id));
        assertEquals(new OrderId(id), StrongTypedIds.wrap(OrderId.class, id));
        assertEquals(new OrderCode("ABC"), StrongTypedIds.wrap(OrderCode.class, "ABC"));
        assertEquals(new Seat(12), StrongTypedIds.wrap(Seat.class, 12));
        assertEquals("k", StrongTypedIds.wrap(CustomerKey.class, "k").value());
        assertEquals(7L, StrongTypedIds.wrap(TicketNumber.class, 7L).getValue());
    }

    @Test
    void wrapping_a_value_of_another_type_is_refused_naming_the_types_and_not_the_value() {
        var refused = assertThrows(IllegalArgumentException.class, () -> StrongTypedIds.wrap(OrderId.class, "secret-text"));
        assertFalse(refused.getMessage().contains("secret-text"));
        assertTrue(refused.getMessage().contains(OrderId.class.getName()));

        assertThrows(IllegalArgumentException.class, () -> StrongTypedIds.wrap(UUID.class, "secret-text"));
        assertThrows(IllegalArgumentException.class, () -> StrongTypedIds.wrap(Pair.class, "secret-text"));
    }
}
