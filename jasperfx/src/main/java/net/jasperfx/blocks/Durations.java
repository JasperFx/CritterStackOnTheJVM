package net.jasperfx.blocks;

import java.time.Duration;

final class Durations {
    private Durations() {
    }

    /** In nanoseconds, or the longest wait there is: {@code Duration.toNanos} throws past 292 years. */
    static long nanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            return duration.isNegative() ? 0 : Long.MAX_VALUE;
        }
    }
}
