package net.jasperfx.projections;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import net.jasperfx.AgentStatus;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.daemon.DeadLetterEvent;
import net.jasperfx.events.daemon.ErrorHandlingOptions;
import net.jasperfx.events.daemon.ShardExecutionMode;
import net.jasperfx.events.daemon.SubscriptionAgent;

/** A subscription agent that keeps what it was told, in place of the substitutes of JasperFx's EventTests. */
public final class FakeAgent implements SubscriptionAgent {
    public final List<Long> skipped = new ArrayList<>();
    private final ShardName name;

    public FakeAgent(ShardName name) {
        this.name = name;
    }

    public FakeAgent() {
        this(new ShardName("name"));
    }

    @Override public long position() { return 0; }
    @Override public AgentStatus status() { return AgentStatus.RUNNING; }
    @Override public Instant pausedTime() { return null; }
    @Override public void markHighWater(long sequence) { }
    @Override public void recordDeadLetterEvent(DeadLetterEvent event) { }
    @Override public void markSkipped(long sequence) { skipped.add(sequence); }
    @Override public ShardExecutionMode mode() { return ShardExecutionMode.CONTINUOUS; }
    @Override public ErrorHandlingOptions errorOptions() { return new ErrorHandlingOptions(); }
    @Override public ShardName name() { return name; }
    @Override public AsyncOptions options() { return new AsyncOptions(); }
    @Override public void markSuccess(long processedCeiling) { }
    @Override public void reportCriticalFailure(Throwable failure) { }
    @Override public void reportCriticalFailure(Throwable failure, long lastProcessed) { }
    @Override public void recordDeadLetterEvent(EventEnvelope<?> event, Throwable failure) { }
}
