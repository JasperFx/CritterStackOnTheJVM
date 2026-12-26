package net.jasperfx.events.daemon;

import java.time.Instant;
import java.util.UUID;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.SequentialGuid;
import net.jasperfx.projections.ShardName;

/**
 * The record of an event a shard skipped because its projection failed on it. JasperFx's
 * {@code DeadLetterEvent}, a document a store keeps; it names the event by its sequence and never holds its
 * data.
 */
public class DeadLetterEvent {
    private UUID id;
    private String projectionName;
    private String shardName;
    private Instant timestamp;
    private String exceptionMessage;
    private String exceptionType;
    private long eventSequence;
    private String tenantId;

    /** An empty record, for a store to read into. */
    public DeadLetterEvent() {
    }

    /** The record of one event's failure in one shard, with an id of its own. */
    public DeadLetterEvent(EventEnvelope<?> event, ShardName shardName, ApplyEventException exception) {
        this.id = SequentialGuid.nextPostgresOrder();
        this.projectionName = shardName.name();
        this.shardName = shardName.shardKey();
        this.timestamp = Instant.now();
        this.exceptionMessage = exception.getMessage();
        this.eventSequence = event.sequence();
        this.tenantId = event.tenantId();
        var cause = exception.getCause();
        this.exceptionType = cause == null ? null : cause.getClass().getSimpleName();
    }

    public UUID id() { return id; }

    public DeadLetterEvent id(UUID id) { this.id = id; return this; }

    /** The projection's name, the first part of the shard's name. */
    public String projectionName() { return projectionName; }

    public DeadLetterEvent projectionName(String projectionName) { this.projectionName = projectionName; return this; }

    /** The shard's key. JasperFx calls this member {@code ShardName}, and so does the stored document. */
    public String shardName() { return shardName; }

    public DeadLetterEvent shardName(String shardName) { this.shardName = shardName; return this; }

    public Instant timestamp() { return timestamp; }

    public DeadLetterEvent timestamp(Instant timestamp) { this.timestamp = timestamp; return this; }

    public String exceptionMessage() { return exceptionMessage; }

    public DeadLetterEvent exceptionMessage(String exceptionMessage) { this.exceptionMessage = exceptionMessage; return this; }

    /** The short name of the class of the projection's own failure. */
    public String exceptionType() { return exceptionType; }

    public DeadLetterEvent exceptionType(String exceptionType) { this.exceptionType = exceptionType; return this; }

    public long eventSequence() { return eventSequence; }

    public DeadLetterEvent eventSequence(long eventSequence) { this.eventSequence = eventSequence; return this; }

    public String tenantId() { return tenantId; }

    public DeadLetterEvent tenantId(String tenantId) { this.tenantId = tenantId; return this; }

    /**
     * Whether this record and the failure are about the same event of the same shard. A tenant that either side
     * does not know does not veto the match.
     */
    public boolean describesSameFailureAs(ShardName shardName, ShardFailure failure) {
        var event = failure.event();
        if (event == null) return false;

        return java.util.Objects.equals(projectionName, shardName.name())
            && java.util.Objects.equals(this.shardName, shardName.shardKey())
            && eventSequence == event.sequence()
            && (event.tenantId() == null || tenantId == null || tenantId.equals(event.tenantId()));
    }

    @Override
    public String toString() {
        return "ProjectionName: " + projectionName + ", ShardName: " + shardName + ", EventSequence: " + eventSequence;
    }
}
