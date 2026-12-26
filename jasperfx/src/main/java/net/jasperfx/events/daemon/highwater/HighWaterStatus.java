package net.jasperfx.events.daemon.highwater;

/** What a reading of the high-water mark says against the one before it. JasperFx's {@code HighWaterStatus}. */
public enum HighWaterStatus {
    /** The mark is at the highest sequence; there is nothing to wait for. */
    CAUGHT_UP,
    /** The mark moved. */
    CHANGED,
    /** The mark did not move although the sequence is ahead of it: there is a gap in the sequence. */
    STALE
}
