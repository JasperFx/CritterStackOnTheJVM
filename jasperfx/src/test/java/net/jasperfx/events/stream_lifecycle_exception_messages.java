package net.jasperfx.events;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ported from Marten 10.7.0's {@code CoreTests/Exceptions/stream_lifecycle_exception_messages.cs}: both messages
 * say the failure and the remedy. The calls they name are the JVM's ({@code startStream}, not {@code StartStream}).
 */
class stream_lifecycle_exception_messages {
    @Test
    void collision_message_keeps_the_id_and_names_the_alternatives() {
        var id = UUID.randomUUID();
        var ex = new ExistingStreamIdCollisionException(id, String.class);

        assertTrue(ex.getMessage().startsWith("Stream with id '" + id + "' already exists."), ex.getMessage());
        assertTrue(ex.getMessage().contains("startStream requires a new id"), ex.getMessage());
        assertTrue(ex.getMessage().contains("append"), ex.getMessage());
        assertTrue(ex.getMessage().contains("fetchForWriting"), ex.getMessage());
        assertEquals(id, ex.id());
        assertEquals(String.class, ex.aggregateType());
    }

    @Test
    void nonexistent_stream_message_keeps_the_id_and_names_the_two_ways_in() {
        var ex = new NonExistentStreamException("quest-1");

        assertTrue(ex.getMessage().startsWith("Attempt to append to a nonexistent event stream 'quest-1'."), ex.getMessage());
        assertTrue(ex.getMessage().contains("appendOptimistic"), ex.getMessage());
        assertTrue(ex.getMessage().contains("appendExclusive"), ex.getMessage());
        assertTrue(ex.getMessage().contains("startStream"), ex.getMessage());
        assertEquals("quest-1", ex.id());
    }
}
