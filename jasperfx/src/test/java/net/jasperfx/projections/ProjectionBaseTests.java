package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.BEvent;
import org.junit.jupiter.api.Test;

/**
 * JVM only. JasperFx v3.38.1 tests {@code ProjectionBase} and {@code EventFilterable} through the projection
 * types built on them; these are the members themselves, which the multi-stream and event projections inherit.
 */
class ProjectionBaseTests {
    static class TripSummaries extends ProjectionBase {
        TripSummaries() {
            registerPublishedType(String.class);
        }
    }

    @Test
    void the_name_is_the_class_name_until_set() {
        var projection = new TripSummaries();
        assertEquals("TripSummaries", projection.name());

        projection.name("Trips");
        assertEquals("Trips", projection.name());
    }

    @Test
    void the_version_is_one_until_set_and_never_negative() {
        var projection = new TripSummaries();
        assertEquals(1, projection.version());

        projection.version(3);
        assertEquals(3, projection.version());
        assertThrows(IllegalArgumentException.class, () -> projection.version(-1));
        assertEquals(3, projection.version());
    }

    @Test
    void the_lifecycle_is_async_until_set() {
        var projection = new TripSummaries();
        assertEquals(ProjectionLifecycle.ASYNC, projection.lifecycle());

        projection.lifecycle(ProjectionLifecycle.INLINE);
        assertEquals(ProjectionLifecycle.INLINE, projection.lifecycle());
    }

    @Test
    void published_types_are_the_registered_ones_and_the_storage_types_once_each() {
        var projection = new TripSummaries();
        projection.options().storageTypes().add(Integer.class);
        projection.options().storageTypes().add(String.class);

        assertEquals(List.of(String.class, Integer.class), List.copyOf(projection.publishedTypes()));
    }

    @Test
    void the_side_effect_gate_is_the_options() {
        var projection = new TripSummaries();
        assertTrue(projection.gateSideEffectsBehindPriorVersion());

        projection.gateSideEffectsBehindPriorVersion(false);
        assertFalse(projection.options().gateSideEffectsBehindPriorVersion());
    }

    @Test
    void the_event_filter_starts_open() {
        var projection = new TripSummaries();

        assertTrue(projection.includedEventTypes().isEmpty());
        assertNull(projection.streamType());
        assertFalse(projection.includeArchivedEvents());
        assertFalse(projection.includeEventTags());

        projection.includeType(AEvent.class);
        projection.includeType(BEvent.class);
        projection.filterIncomingEventsOnStreamType(TripSummaries.class);
        projection.includeArchivedEvents(true);

        assertEquals(List.of(AEvent.class, BEvent.class), projection.includedEventTypes());
        assertEquals(TripSummaries.class, projection.streamType());
        assertTrue(projection.includeArchivedEvents());
    }
}
