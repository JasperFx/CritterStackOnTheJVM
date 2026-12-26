package net.jasperfx.events.daemon.highwater;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** EventTests/Daemon/HighWaterStatisticsTests.cs (JasperFx v3.38.1). */
class HighWaterStatisticsTests {
    @Test
    void has_changed() {
        var statistics = new HighWaterStatistics().lastMark(5L).currentMark(5L);
        assertFalse(statistics.hasChanged());

        statistics.currentMark(10L);
        assertTrue(statistics.hasChanged());
    }

    @Test
    void caught_up() {
        var previous = new HighWaterStatistics().currentMark(11L).highestSequence(20L);
        var statistics = new HighWaterStatistics();
        statistics.highestSequence(previous.highestSequence()).currentMark(previous.highestSequence());

        assertEquals(HighWaterStatus.CAUGHT_UP, statistics.interpretStatus(previous));
    }

    @Test
    void no_change() {
        var previous = new HighWaterStatistics().currentMark(10L).highestSequence(10L);
        var statistics = new HighWaterStatistics().currentMark(10L).highestSequence(10L);

        assertEquals(HighWaterStatus.CAUGHT_UP, statistics.interpretStatus(previous));
    }

    @Test
    void changed() {
        var previous = new HighWaterStatistics().currentMark(11L).highestSequence(15L);
        var statistics = new HighWaterStatistics().currentMark(22L).highestSequence(30L);

        assertEquals(HighWaterStatus.CHANGED, statistics.interpretStatus(previous));
    }

    @Test
    void falling_behind_when_sequence_is_not_progressing() {
        var previous = new HighWaterStatistics().currentMark(11L).highestSequence(15L)
            .timestamp(Instant.now().minus(Duration.ofSeconds(1)));
        var statistics = new HighWaterStatistics().currentMark(11L).highestSequence(15L).timestamp(Instant.now());

        assertEquals(HighWaterStatus.STALE, statistics.interpretStatus(previous));
    }

    @Test
    void falling_behind_when_sequence_is_progressing() {
        var previous = new HighWaterStatistics().currentMark(11L).highestSequence(15L)
            .timestamp(Instant.now().minus(Duration.ofSeconds(1)));
        var statistics = new HighWaterStatistics().currentMark(11L).highestSequence(30L).timestamp(Instant.now());

        assertEquals(HighWaterStatus.STALE, statistics.interpretStatus(previous));
    }

    @Test
    void stale_when_sequence_is_progressing() {
        var previous = new HighWaterStatistics().currentMark(11L).highestSequence(15L)
            .timestamp(Instant.now().minus(Duration.ofSeconds(4)));
        var statistics = new HighWaterStatistics().currentMark(11L).highestSequence(30L).timestamp(Instant.now());

        assertEquals(HighWaterStatus.STALE, statistics.interpretStatus(previous));
    }
}
