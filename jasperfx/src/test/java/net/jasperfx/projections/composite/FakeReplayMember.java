package net.jasperfx.projections.composite;

import java.util.Collection;
import java.util.List;
import net.jasperfx.projections.AsyncOptions;
import net.jasperfx.projections.AsyncShard;
import net.jasperfx.projections.InlineProjection;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.ProjectionSource;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.SubscriptionType;

/** EventTests/Projections/Composite/CompositeProjectionReplayTests.cs, {@code FakeReplayMember}: a member that only names itself. */
public final class FakeReplayMember implements ProjectionSource {
    private final String name;
    private final boolean canParticipate;
    private final AsyncOptions options = new AsyncOptions();

    public FakeReplayMember(String name, boolean canParticipate) {
        this.name = name;
        this.canParticipate = canParticipate;
    }

    public FakeReplayMember(String name) {
        this(name, true);
    }

    @Override public String name() { return name; }
    @Override public int version() { return 1; }
    @Override public SubscriptionType type() { return SubscriptionType.SINGLE_STREAM_PROJECTION; }
    @Override public ProjectionLifecycle lifecycle() { return ProjectionLifecycle.ASYNC; }
    @Override public Class<?> implementationType() { return getClass(); }
    @Override public AsyncOptions options() { return options; }
    @Override public boolean canParticipateInCompositeReplay() { return canParticipate; }
    @Override public List<ShardName> shardNames() { return List.of(new ShardName(name, ShardName.ALL, 1)); }
    @Override public List<AsyncShard> shards() { throw new UnsupportedOperationException(); }
    @Override public InlineProjection buildForInline() { throw new UnsupportedOperationException(); }
    @Override public Collection<Class<?>> publishedTypes() { return List.of(); }
}
