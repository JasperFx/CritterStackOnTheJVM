package net.jasperfx.events.daemon;

import java.time.Instant;
import net.jasperfx.AgentStatus;

/**
 * One running shard, as the model sees it: where it is, how it is, and the marks an event range sets on it.
 * JasperFx's {@code ISubscriptionAgent} without its running part: starting, stopping, draining and replaying,
 * the metrics and the write governors are the daemon's, which adds them when it is built.
 */
public interface SubscriptionAgent extends SubscriptionController {
    /** The last sequence the shard processed. */
    long position();

    AgentStatus status();

    /** The high-water mark the shard last heard of. */
    default long highWaterMark() { return 0; }

    /** When the shard paused, or null while it has not. */
    Instant pausedTime();

    /** Why the shard stopped or paused, or null. */
    default ShardFailure failure() { return null; }

    void markHighWater(long sequence);

    void recordDeadLetterEvent(DeadLetterEvent event);

    /** An event of this sequence was left out of its range after it failed. */
    void markSkipped(long sequence);

    /** Whether the shard runs with its side effects off, as a rebuild does. */
    default boolean sideEffectsSuppressed() { return false; }

    /** How many identities the shard has parked. */
    default int parkedCount() { return 0; }
}
