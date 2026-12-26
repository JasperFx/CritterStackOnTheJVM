package net.jasperfx.events.daemon.highwater;

/** How an operator's request to advance the high-water mark ended. JasperFx's {@code HighWaterAdvanceOutcome}. */
public enum HighWaterAdvanceOutcome {
    /** The mark was moved to the committed ceiling. */
    ADVANCED,
    /** The mark was already there. */
    ALREADY_AT_CEILING,
    /** The mark was not where the request expected it, so nothing was moved. */
    REFUSED_STALE_EXPECTATION
}
