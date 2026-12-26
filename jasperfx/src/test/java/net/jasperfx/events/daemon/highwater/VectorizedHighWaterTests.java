package net.jasperfx.events.daemon.highwater;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * EventTests/Daemon/HighWater/VectorizedHighWaterTests.cs (JasperFx v3.38.1): its two facts about the vector
 * and the detector's defaults. The others poll through {@code VectorizedHighWaterMonitor}, which the tenancy
 * node ports. The fact of EventTests/HighWaterAdvanceTests.cs about a preview is here too; the rest of that
 * class drives the daemon.
 */
class VectorizedHighWaterTests {
    private static HighWaterStatistics stat(String tenantId, long current, long highest) {
        return new HighWaterStatistics().tenantId(tenantId).currentMark(current).highestSequence(highest).lastMark(current);
    }

    @Test
    void high_water_vector_ceiling_lookup_per_tenant_and_global() {
        var vector = new HighWaterVector(List.of(stat("t1", 10, 12), stat("t2", 7, 7), stat(null, 99, 99)));

        assertEquals(10L, vector.ceilingFor("t1"));
        assertEquals(7L, vector.ceilingFor("t2"));
        assertEquals(99L, vector.ceilingFor(null)); // the store's own mark
        assertNull(vector.ceilingFor("missing"));

        assertEquals(2, vector.tenantCount());
        assertEquals(99, vector.global().currentMark());
    }

    @Test
    void default_detector_has_no_tenant_dimension_and_returns_a_global_one_entry_vector() {
        // a store that does not partition its events keeps its one mark: the default wraps detect()
        HighWaterDetector detector = new GlobalOnlyDetector(42);

        var vector = detector.detectForTenants(List.of("t1", "t2"));

        assertEquals(0, vector.tenantCount());
        assertNotNull(vector.global());
        assertEquals(42L, vector.ceilingFor(null));
        assertFalse(detector.supportsTenantPartitioning());
        assertEquals(42, detector.fetchCommittedHighWaterCeiling());
    }

    /** EventTests/HighWaterAdvanceTests.cs. */
    @ParameterizedTest
    @CsvSource({"10, 20, true", "20, 20, false", "25, 20, false"})
    void a_preview_would_advance_only_below_the_ceiling(long current, long ceiling, boolean expected) {
        assertEquals(expected, new HighWaterMarkPreview("main", null, current, ceiling, 0).wouldAdvance());
    }

    private static final class GlobalOnlyDetector implements HighWaterDetector {
        private final long mark;

        GlobalOnlyDetector(long mark) {
            this.mark = mark;
        }

        @Override public URI databaseUri() { return URI.create("fake://db"); }

        @Override public HighWaterStatistics detect() { return new HighWaterStatistics().currentMark(mark).highestSequence(mark); }

        @Override public HighWaterStatistics detectInSafeZone() { return detect(); }
    }
}
