package net.jasperfx.events.daemon;

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import net.jasperfx.events.Event;
import org.junit.jupiter.api.Test;

/**
 * EventTests/Daemon/ApplyEventExceptionMessageTests.cs (JasperFx v3.38.1).
 *
 * <p>JasperFx ends the message with a line that links to its error reference. The exceptions of this module
 * carry no such line, so {@code the_see_line_stays_the_last_line_exactly_once} has no JVM form.
 * {@code a_generic_projected_type_reads_as_code} is {@code a_nested_projected_type_reads_as_code} here: a
 * {@code Class} names no type argument, and the name that takes more than the simple name is a nested class's.
 */
class ApplyEventExceptionMessageTests {
    private static Event<CartCreated> anEvent() {
        return Event.of(new CartCreated(UUID.randomUUID()))
            .sequence(1)
            .id(UUID.fromString("ef14f530-0000-0000-0000-000000000001"));
    }

    @Test
    void the_message_names_the_event_type_the_projected_type_and_the_inner_exception() {
        var inner = new UnsupportedOperationException("TODO: CartItems.apply(CartCreated)");

        var ex = new ApplyEventException(anEvent(), inner, CartItems.class);

        assertEquals(
            "Failure to apply event #1 Id(ef14f530-0000-0000-0000-000000000001) (CartCreated) to CartItems: "
                + "UnsupportedOperationException: TODO: CartItems.apply(CartCreated)",
            ex.getMessage());
        assertSame(inner, ex.getCause());
        assertEquals(CartItems.class, ex.projectedType());
    }

    @Test
    void without_a_projected_type_the_message_still_names_the_event_and_the_inner_exception() {
        var ex = new ApplyEventException(anEvent(), new ArithmeticException("boom"));

        assertNull(ex.projectedType());
        assertEquals(
            "Failure to apply event #1 Id(ef14f530-0000-0000-0000-000000000001) (CartCreated): ArithmeticException: boom",
            ex.getMessage());
    }

    @Test
    void the_message_is_composed_when_read_so_a_rethrowing_wrapper_can_name_the_projected_type() {
        var ex = new ApplyEventException(anEvent(), new IllegalStateException("nope"));
        assertFalse(ex.getMessage().contains(" to CartItems"));

        // what the aggregation's rethrowing wrapper does
        ex.projectedType(CartItems.class);

        assertTrue(ex.getMessage().contains("(CartCreated) to CartItems: IllegalStateException: nope"));
        assertTrue(ex.toString().contains("(CartCreated) to CartItems: IllegalStateException: nope"));
    }

    @Test
    void a_nested_projected_type_reads_as_code() {
        var ex = new ApplyEventException(anEvent(), new RuntimeException("x"), Inner.class);

        assertTrue(ex.getMessage().contains(" to ApplyEventExceptionMessageTests.Inner: "), ex.getMessage());
    }

    static class Inner {}
}

// Top-level, as in the C# file: a nested class is named with its outer class, as .NET's ShortNameInCode names it.
record CartCreated(UUID cartId) {}

class CartItems {}
