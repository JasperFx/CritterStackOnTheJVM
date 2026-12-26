package net.jasperfx.projections;

/** How far a scan for one identity's events has read. */
public record IdentityScanProgress(long scannedThrough, long ceiling, int eventsFound) {
}
