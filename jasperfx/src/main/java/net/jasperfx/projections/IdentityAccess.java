package net.jasperfx.projections;

import java.util.Objects;

/**
 * How a projection finds the events of one of its identities, and why. The daemon reads it to decide whether a
 * failing identity can be parked and replayed by itself. JasperFx's {@code IdentityAccess}.
 *
 * @param accessClass  the way, JasperFx's {@code Class}
 * @param reason       a sentence for a person, saying why
 * @param completeFrom for a slice index, the sequence from which the index is complete; null otherwise
 */
public record IdentityAccess(IdentityAccessClass accessClass, String reason, Long completeFrom) {
    private static final IdentityAccess SINGLE_STREAM = new IdentityAccess(
        IdentityAccessClass.SINGLE_STREAM, "A single-stream projection: an identity's events are its stream.");

    public IdentityAccess {
        Objects.requireNonNull(accessClass, "accessClass");
        Objects.requireNonNull(reason, "reason");
    }

    public IdentityAccess(IdentityAccessClass accessClass, String reason) {
        this(accessClass, reason, null);
    }

    /** Whether the events found are exactly the identity's: every way but a scan. */
    public boolean exact() {
        return switch (accessClass) {
            case SINGLE_STREAM, STREAM, TAG, SLICE_INDEX -> true;
            default -> false;
        };
    }

    /** Whether a failing identity can be set aside while the shard goes on. */
    public boolean canPark() { return exact(); }

    /** Where the identity's events are read from, or null when only a scan finds them. */
    public IdentityEventSource source() {
        return switch (accessClass) {
            case SINGLE_STREAM, STREAM -> IdentityEventSource.STREAM;
            case TAG -> IdentityEventSource.TAG;
            case SLICE_INDEX -> IdentityEventSource.SLICE_INDEX;
            default -> null;
        };
    }

    public IdentityAccess withCompleteFrom(Long completeFrom) {
        return new IdentityAccess(accessClass, reason, completeFrom);
    }

    public static IdentityAccess singleStream() { return SINGLE_STREAM; }

    public static IdentityAccess notSupported(String reason) {
        return new IdentityAccess(IdentityAccessClass.NOT_SUPPORTED, reason);
    }

    public static IdentityAccess scanOnly(String reason) {
        return new IdentityAccess(IdentityAccessClass.SCAN_ONLY, reason);
    }

    public static IdentityAccess sliceIndex(String reason) {
        return new IdentityAccess(IdentityAccessClass.SLICE_INDEX, reason);
    }

    @Override
    public String toString() { return accessClass.dotNetName() + ": " + reason; }
}
