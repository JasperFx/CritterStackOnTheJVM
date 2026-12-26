package net.jasperfx.events.daemon.highwater;

/** The result of advancing the high-water mark by hand. JasperFx's {@code HighWaterMarkAdvance}. */
public record HighWaterMarkAdvance(
    String databaseIdentifier, String tenantId, HighWaterAdvanceOutcome outcome, long previousMark, long newMark,
    long skippedSequenceCount) {
}
