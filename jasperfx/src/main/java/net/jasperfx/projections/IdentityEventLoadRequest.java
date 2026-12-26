package net.jasperfx.projections;

import java.util.List;
import net.jasperfx.events.daemon.ParkedIdentityText;

/**
 * One read of a store for the events of one identity, from one source, in a window of sequences. JasperFx's
 * {@code IdentityEventLoadRequest}.
 */
public final class IdentityEventLoadRequest {
    private final IdentityEventSource source;
    private final String tenantId;
    private final Object identity;
    private final Object identityValue;
    private final long afterSequence;
    private final long ceiling;
    private final int limit;
    private Class<?> tagType;
    private String projectionName;
    private int projectionVersion = 1;
    private List<Class<?>> eventTypes = List.of();
    private boolean includeArchivedEvents;
    private boolean skipSerializationErrors;
    private boolean includeTags;

    /**
     * @param tenantId null to read every tenant
     * @param identity null for a scan
     */
    public IdentityEventLoadRequest(
        IdentityEventSource source, String tenantId, Object identity, long afterSequence, long ceiling, int limit) {
        this.source = source;
        this.tenantId = tenantId;
        this.identity = identity;
        this.afterSequence = afterSequence;
        this.ceiling = ceiling;
        this.limit = limit;
        this.identityValue = identity == null ? null : ParkedIdentityText.unwrap(identity);
    }

    public IdentityEventSource source() { return source; }

    public String tenantId() { return tenantId; }

    public Object identity() { return identity; }

    /** The identity's simple value, which the read binds. */
    public Object identityValue() { return identityValue; }

    /** Events after this sequence. */
    public long afterSequence() { return afterSequence; }

    /** Events up to this sequence. */
    public long ceiling() { return ceiling; }

    public int limit() { return limit; }

    /** The tag type of a read by tag. */
    public Class<?> tagType() { return tagType; }

    public IdentityEventLoadRequest tagType(Class<?> tagType) { this.tagType = tagType; return this; }

    public String projectionName() { return projectionName; }

    public IdentityEventLoadRequest projectionName(String projectionName) { this.projectionName = projectionName; return this; }

    public int projectionVersion() { return projectionVersion; }

    public IdentityEventLoadRequest projectionVersion(int projectionVersion) { this.projectionVersion = projectionVersion; return this; }

    /** The event types to read; empty for every type. */
    public List<Class<?>> eventTypes() { return eventTypes; }

    public IdentityEventLoadRequest eventTypes(List<Class<?>> eventTypes) { this.eventTypes = List.copyOf(eventTypes); return this; }

    public boolean includeArchivedEvents() { return includeArchivedEvents; }

    public IdentityEventLoadRequest includeArchivedEvents(boolean value) { this.includeArchivedEvents = value; return this; }

    public boolean skipSerializationErrors() { return skipSerializationErrors; }

    public IdentityEventLoadRequest skipSerializationErrors(boolean value) { this.skipSerializationErrors = value; return this; }

    public boolean includeTags() { return includeTags; }

    public IdentityEventLoadRequest includeTags(boolean value) { this.includeTags = value; return this; }

    @Override
    public String toString() {
        return source.dotNetName() + " " + identityValue + " (tenant " + (tenantId == null ? "*" : tenantId) + ") in ("
            + afterSequence + ", " + ceiling + "], limit " + limit;
    }
}
