package net.jasperfx.projections;

import java.time.Duration;

/**
 * How long a multi-stream projection's slice index keeps its rows. JasperFx's {@code SliceIndexRetention}:
 * {@link #full()} keeps every row, {@link #forParking(Duration)} keeps the window parking needs.
 */
public final class SliceIndexRetention {
    private static final SliceIndexRetention FULL = new SliceIndexRetention(null);

    private final Duration window;

    private SliceIndexRetention(Duration window) {
        this.window = window;
    }

    /**
     * Keeps the rows of the last window, which is enough to replay a parked identity.
     *
     * @throws IllegalArgumentException when the window is not positive
     */
    public static SliceIndexRetention forParking(Duration window) {
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("The retention window has to be positive.");
        }
        return new SliceIndexRetention(window);
    }

    /** Keeps every row, which lets one identity be rebuilt from the index. */
    public static SliceIndexRetention full() { return FULL; }

    /** The window kept, or null when every row is kept. */
    public Duration window() { return window; }

    public boolean isFull() { return window == null; }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof SliceIndexRetention other && java.util.Objects.equals(window, other.window);
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hashCode(window);
    }

    @Override
    public String toString() {
        return isFull() ? "Full" : "ForParking(" + window + ")";
    }
}
