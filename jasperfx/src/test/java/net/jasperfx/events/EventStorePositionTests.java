package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code EventStorePositionTests} in EventTests/Daemon/ProjectionPositionWaitTests.cs (JasperFx v3.38.1). Its
 * fact about the JSON form belongs to whoever serializes a position; the rest of the file waits on a running
 * daemon.
 */
class EventStorePositionTests {
    @ParameterizedTest
    @CsvSource(value = {
        "NULL, NULL, 1",
        "main, NULL, 42",
        "NULL, tenant-a, 7",
        "postgres://db1/marten, *DEFAULT*, 9000000000",
        "a/b, c d%, 3"}, nullValues = "NULL")
    void the_text_form_round_trips(String database, String tenant, long sequence) {
        var position = new EventStorePosition(database, tenant, sequence);

        var text = position.toString();
        assertFalse(text.contains(" "));
        assertEquals(2, text.chars().filter(c -> c == '/').count());

        assertEquals(position, EventStorePosition.parse(text));
    }

    @Test
    void a_position_with_no_database_or_tenant_is_short() {
        assertEquals("//42", new EventStorePosition(null, null, 42).toString());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "42", "a/b/c", "a/b/-1", "a/b/1/2"})
    void anything_else_is_not_a_position(String text) {
        assertNull(EventStorePosition.tryParse(text));

        if (text != null) assertThrows(IllegalArgumentException.class, () -> EventStorePosition.parse(text));
    }

    /** JVM only: the text is .NET's, character for character, so a position one runtime printed the other reads. */
    @Test
    void the_text_is_escaped_as_dot_net_escapes_it() {
        assertEquals("postgres%3A%2F%2Fdb1%2Fmarten/%2ADEFAULT%2A/9000000000",
            new EventStorePosition("postgres://db1/marten", "*DEFAULT*", 9_000_000_000L).toString());
        assertEquals("a%2Fb/c%20d%25/3", new EventStorePosition("a/b", "c d%", 3).toString());
    }
}
