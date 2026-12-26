package net.jasperfx.events.daemon;

import net.jasperfx.events.EventEnvelope;
import net.jasperfx.projections.AsyncOptions;
import net.jasperfx.projections.ShardName;

/**
 * What a running shard offers the code that executes its pages: its settings, and the calls that report how a
 * page went. JasperFx's {@code ISubscriptionController}, blocking.
 */
public interface SubscriptionController {
    ShardExecutionMode mode();

    ErrorHandlingOptions errorOptions();

    ShardName name();

    AsyncOptions options();

    /** The shard has processed every event up to this sequence. */
    void markSuccess(long processedCeiling);

    /** A rebuild holds the range up to this sequence in memory, not yet written. Nothing unless overridden. */
    default void markRangeBuffered(long ceiling) {
    }

    void reportCriticalFailure(Throwable failure);

    void reportCriticalFailure(Throwable failure, long lastProcessed);

    void recordDeadLetterEvent(EventEnvelope<?> event, Throwable failure);
}
