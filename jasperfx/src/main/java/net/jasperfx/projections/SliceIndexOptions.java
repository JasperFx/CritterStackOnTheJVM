package net.jasperfx.projections;

import java.time.Duration;
import java.util.Objects;

/**
 * The settings of a multi-stream projection's slice index: the record of which events went to which identity.
 * JasperFx's {@code SliceIndexOptions}, with its defaults.
 */
public final class SliceIndexOptions {
    private SliceIndexRetention retention = SliceIndexRetention.forParking(Duration.ofDays(7));
    private SliceIndexGroupingReplay customGroupingReplay = SliceIndexGroupingReplay.AS_RECORDED;
    private Duration pruneInterval = Duration.ofHours(1);

    /** How long rows are kept. Seven days, for parking, by default. */
    public SliceIndexRetention retention() { return retention; }

    public SliceIndexOptions retention(SliceIndexRetention retention) {
        this.retention = Objects.requireNonNull(retention, "retention");
        return this;
    }

    public SliceIndexGroupingReplay customGroupingReplay() { return customGroupingReplay; }

    public SliceIndexOptions customGroupingReplay(SliceIndexGroupingReplay value) {
        this.customGroupingReplay = Objects.requireNonNull(value, "value");
        return this;
    }

    /** How often rows past the retention are removed. One hour by default. */
    public Duration pruneInterval() { return pruneInterval; }

    public SliceIndexOptions pruneInterval(Duration pruneInterval) {
        this.pruneInterval = Objects.requireNonNull(pruneInterval, "pruneInterval");
        return this;
    }

    /** Keeps every row. Returns this. */
    public SliceIndexOptions keepEverything() {
        retention = SliceIndexRetention.full();
        return this;
    }

    /** Runs a custom grouper again on a replay. Returns this. */
    public SliceIndexOptions rerunCustomGroupingOnReplay() {
        customGroupingReplay = SliceIndexGroupingReplay.RERUN_GROUPING;
        return this;
    }
}
