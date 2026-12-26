package net.jasperfx.events.daemon;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * An identity of a projection that a shard set aside after its events failed, so that the shard goes on with the
 * others: one row of the parked identities. JasperFx's {@code ParkedIdentity}; made with {@link #builder}.
 *
 * @param projectionName the projection's name
 * @param projectionVersion the projection's version
 * @param shardKey the shard's key
 * @param tenantId the tenant of the identity
 * @param identity the identity as the projection has it
 * @param identityText the identity as stored ({@link ParkedIdentityText#format})
 * @param identityType the stored name of the identity's simple type ({@link ParkedIdentityText#typeNameOf})
 * @param naturalKey the document's natural key, when it has one
 * @param firstFailingSequence the sequence of the event that failed
 * @param resumeAfter the sequence after which the identity's events are held back
 * @param category the kind of failure
 * @param exceptionType the failure's type name
 * @param exceptionMessage the failure's message
 * @param eventTypeName the failing event's type name
 * @param eventId the failing event's id
 * @param failingStream the failing event's stream, as text
 * @param parkedAt when the identity was parked
 * @param replayAttempts how many replays were tried
 * @param lastAttemptAt when the last replay was tried
 * @param lastAttemptError how the last replay failed
 * @param requestedAction what an operator asked for, when anything
 * @param requestedAt when the operator asked
 */
public record ParkedIdentity(
    String projectionName,
    int projectionVersion,
    String shardKey,
    String tenantId,
    Object identity,
    String identityText,
    String identityType,
    String naturalKey,
    long firstFailingSequence,
    long resumeAfter,
    ShardFailureCategory category,
    String exceptionType,
    String exceptionMessage,
    String eventTypeName,
    UUID eventId,
    String failingStream,
    Instant parkedAt,
    int replayAttempts,
    Instant lastAttemptAt,
    String lastAttemptError,
    ParkedAction requestedAction,
    Instant requestedAt) {

    public ParkedIdentity {
        Objects.requireNonNull(projectionName, "projectionName");
        Objects.requireNonNull(shardKey, "shardKey");
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(identityText, "identityText");
        Objects.requireNonNull(identityType, "identityType");
    }

    /** The row's key. */
    public ParkedIdentityKey key() {
        return new ParkedIdentityKey(projectionName, projectionVersion, shardKey, tenantId, identityText);
    }

    /**
     * A builder for the identity of a projection's shard and tenant, with the stored text and type name read
     * from the identity.
     */
    public static Builder builder(String projectionName, String shardKey, String tenantId, Object identity) {
        var builder = new Builder();
        builder.projectionName = projectionName;
        builder.shardKey = shardKey;
        builder.tenantId = tenantId;
        builder.identity = identity;
        builder.identityText = ParkedIdentityText.format(identity);
        builder.identityType = ParkedIdentityText.typeNameOf(identity);
        return builder;
    }

    /** A builder holding this row's values, for a changed copy. */
    public Builder toBuilder() {
        var builder = new Builder();
        builder.projectionName = projectionName;
        builder.projectionVersion = projectionVersion;
        builder.shardKey = shardKey;
        builder.tenantId = tenantId;
        builder.identity = identity;
        builder.identityText = identityText;
        builder.identityType = identityType;
        builder.naturalKey = naturalKey;
        builder.firstFailingSequence = firstFailingSequence;
        builder.resumeAfter = resumeAfter;
        builder.category = category;
        builder.exceptionType = exceptionType;
        builder.exceptionMessage = exceptionMessage;
        builder.eventTypeName = eventTypeName;
        builder.eventId = eventId;
        builder.failingStream = failingStream;
        builder.parkedAt = parkedAt;
        builder.replayAttempts = replayAttempts;
        builder.lastAttemptAt = lastAttemptAt;
        builder.lastAttemptError = lastAttemptError;
        builder.requestedAction = requestedAction;
        builder.requestedAt = requestedAt;
        return builder;
    }

    public static final class Builder {
        private String projectionName;
        private int projectionVersion = 1;
        private String shardKey;
        private String tenantId;
        private Object identity;
        private String identityText;
        private String identityType;
        private String naturalKey;
        private long firstFailingSequence;
        private long resumeAfter;
        private ShardFailureCategory category;
        private String exceptionType;
        private String exceptionMessage;
        private String eventTypeName;
        private UUID eventId;
        private String failingStream;
        private Instant parkedAt;
        private int replayAttempts;
        private Instant lastAttemptAt;
        private String lastAttemptError;
        private ParkedAction requestedAction;
        private Instant requestedAt;

        private Builder() {
        }

        public Builder projectionName(String projectionName) { this.projectionName = projectionName; return this; }

        public Builder projectionVersion(int projectionVersion) { this.projectionVersion = projectionVersion; return this; }

        public Builder shardKey(String shardKey) { this.shardKey = shardKey; return this; }

        public Builder tenantId(String tenantId) { this.tenantId = tenantId; return this; }

        public Builder identity(Object identity) { this.identity = identity; return this; }

        public Builder identityText(String identityText) { this.identityText = identityText; return this; }

        public Builder identityType(String identityType) { this.identityType = identityType; return this; }

        public Builder naturalKey(String naturalKey) { this.naturalKey = naturalKey; return this; }

        public Builder firstFailingSequence(long firstFailingSequence) { this.firstFailingSequence = firstFailingSequence; return this; }

        public Builder resumeAfter(long resumeAfter) { this.resumeAfter = resumeAfter; return this; }

        public Builder category(ShardFailureCategory category) { this.category = category; return this; }

        public Builder exceptionType(String exceptionType) { this.exceptionType = exceptionType; return this; }

        public Builder exceptionMessage(String exceptionMessage) { this.exceptionMessage = exceptionMessage; return this; }

        public Builder eventTypeName(String eventTypeName) { this.eventTypeName = eventTypeName; return this; }

        public Builder eventId(UUID eventId) { this.eventId = eventId; return this; }

        public Builder failingStream(String failingStream) { this.failingStream = failingStream; return this; }

        public Builder parkedAt(Instant parkedAt) { this.parkedAt = parkedAt; return this; }

        public Builder replayAttempts(int replayAttempts) { this.replayAttempts = replayAttempts; return this; }

        public Builder lastAttemptAt(Instant lastAttemptAt) { this.lastAttemptAt = lastAttemptAt; return this; }

        public Builder lastAttemptError(String lastAttemptError) { this.lastAttemptError = lastAttemptError; return this; }

        public Builder requestedAction(ParkedAction requestedAction) { this.requestedAction = requestedAction; return this; }

        public Builder requestedAt(Instant requestedAt) { this.requestedAt = requestedAt; return this; }

        public ParkedIdentity build() {
            return new ParkedIdentity(
                projectionName, projectionVersion, shardKey, tenantId, identity, identityText, identityType, naturalKey, 
                firstFailingSequence, resumeAfter, category,
                exceptionType, exceptionMessage, eventTypeName, eventId, failingStream, 
                parkedAt, replayAttempts, lastAttemptAt, lastAttemptError, requestedAction, requestedAt);
        }
    }
}
