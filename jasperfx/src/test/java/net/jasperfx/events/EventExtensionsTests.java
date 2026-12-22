package net.jasperfx.events;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * EventTests/EventExtensionsTests.cs. {@code unwrap_event_type} and {@code get_event_type_from_method} are not ported:
 * they read handler parameter types at runtime, which the KSP processor does at build time on the JVM (spike 3), and
 * {@code IEvent<AEvent>} has no runtime class to unwrap.
 */
class EventExtensionsTests {
    @Test
    void clone_event_with_new_data() {
        var parent = Event.of(Travel.random(1))
                .streamId(UUID.randomUUID())
                .streamKey(UUID.randomUUID().toString())
                .tenantId(UUID.randomUUID().toString())
                .timestamp(Instant.parse("2026-12-21T00:00:00Z"))
                .version(3)
                .sequence(15)
                .correlationId(UUID.randomUUID().toString())
                .causationId(UUID.randomUUID().toString());

        var child = parent.withData(parent.data().movements().get(0));

        assertEquals(parent.streamId(), child.streamId());
        assertEquals(parent.streamKey(), child.streamKey());
        assertEquals(parent.tenantId(), child.tenantId());
        assertEquals(parent.timestamp(), child.timestamp());
        assertEquals(parent.version(), child.version());
        assertEquals(parent.sequence(), child.sequence());
        assertEquals(parent.correlationId(), child.correlationId());
        assertEquals(parent.causationId(), child.causationId());
    }

    @Test
    void with_data_keeps_the_correlation_and_causation() {
        var parent = Event.of(Travel.random(1))
                .correlationId(UUID.randomUUID().toString())
                .causationId(UUID.randomUUID().toString());

        var child = parent.withData(parent.data().movements().get(0));

        assertEquals(parent.correlationId(), child.correlationId());
        assertEquals(parent.causationId(), child.causationId());
    }
}
