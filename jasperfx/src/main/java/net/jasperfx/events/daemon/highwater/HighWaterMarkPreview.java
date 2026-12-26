package net.jasperfx.events.daemon.highwater;

/**
 * What advancing the high-water mark to the committed ceiling would do, without doing it. JasperFx's
 * {@code HighWaterMarkPreview}.
 */
public record HighWaterMarkPreview(
    String databaseIdentifier, String tenantId, long currentMark, long committedCeiling, long missingSequenceCount) {

    /** True when the ceiling is above the mark. */
    public boolean wouldAdvance() { return committedCeiling > currentMark; }
}
