package net.jasperfx.projections.composite;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import net.jasperfx.events.EventDatabase;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.ShardRole;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.projections.AsyncShard;
import net.jasperfx.projections.HasIdentityAccess;
import net.jasperfx.projections.IdentityAccess;
import net.jasperfx.projections.InlineProjection;
import net.jasperfx.projections.JasperFxProjection;
import net.jasperfx.projections.ProjectionBase;
import net.jasperfx.projections.ProjectionSource;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.SubscriptionType;

/**
 * Several projections run as one shard: the members of a stage see the same page of events side by side, and a
 * later stage also sees what the earlier stages stored and deleted. JasperFx's {@code CompositeProjection}.
 *
 * <p>A composite runs asynchronously only, has one progress row of its own and one per member, and is rebuilt as
 * a unit. Its version is 0 unless set. This class is the composite as it is declared; the execution that runs
 * the stages is the daemon's, on {@link ExecutionStage}'s rules.
 */
public class CompositeProjection extends ProjectionBase implements JasperFxProjection, ProjectionSource, HasIdentityAccess {
    private static final String DOES_NOT_PARK =
        "A composite projection does not park: a member that fails pauses the composite (or skips the event when the error action is Skip).";

    private final List<ProjectionStage> stages = new ArrayList<>();
    private boolean keepUnchangedMembers;

    public CompositeProjection(String name) {
        name(name);
        version(0);
        stages.add(new ProjectionStage(1));
    }

    /** A composite does not park an identity: {@link net.jasperfx.projections.IdentityAccessClass#NOT_SUPPORTED}. */
    @Override
    public IdentityAccess identityAccess() {
        return IdentityAccess.notSupported(DOES_NOT_PARK);
    }

    // ---- members

    /** Adds a member to the first stage. */
    public void add(ProjectionSource projection) {
        add(projection, 1);
    }

    /** Adds a member to a stage, numbered from 1. */
    public void add(ProjectionSource projection, int stageNumber) {
        stageFor(stageNumber).add(projection);
    }

    /** Adds a bare projection to the first stage, as a {@link CompositeProjectionSource}. */
    public CompositeProjectionSource addProjection(JasperFxProjection projection) {
        return addProjection(projection, 1);
    }

    /** Adds a bare projection to a stage, as a {@link CompositeProjectionSource}. */
    public CompositeProjectionSource addProjection(JasperFxProjection projection, int stageNumber) {
        var source = new CompositeProjectionSource(projection);
        stageFor(stageNumber).add(source);
        return source;
    }

    /** The stages in the order they were first asked for. */
    public List<ProjectionStage> stages() { return List.copyOf(stages); }

    /**
     * The stage of that number, made when it is first asked for.
     *
     * @throws IllegalArgumentException when the number is below 1
     */
    public ProjectionStage stageFor(int stageNumber) {
        if (stageNumber <= 0) throw new IllegalArgumentException("The stages of a CompositeProjection are 1-based");

        for (var stage : stages) {
            if (stage.order() == stageNumber) return stage;
        }
        var stage = new ProjectionStage(stageNumber);
        stages.add(stage);
        return stage;
    }

    /** Every member, stage by stage. Members of a nested composite are that composite's. */
    public List<ProjectionSource> allProjections() {
        var all = new ArrayList<ProjectionSource>();
        for (var stage : stages) all.addAll(stage.projections());
        return all;
    }

    /** As {@link #allProjections()}; JasperFx's {@code AllChildren}. */
    public List<ProjectionSource> allChildren() {
        return allProjections();
    }

    // ---- keeping members through a rebuild

    /**
     * Whether a rebuild leaves standing the members whose own progress is ahead of the composite's, which is
     * how one changed member is replayed without the others. Off by default. Only a composite of one stage
     * honors it: a member of a later stage reads what the earlier stages write.
     */
    public boolean keepUnchangedMembers() { return keepUnchangedMembers; }

    public void keepUnchangedMembers(boolean keepUnchangedMembers) {
        this.keepUnchangedMembers = keepUnchangedMembers;
    }

    /** Whether the setting is on and the composite has at most one stage with members. */
    public boolean keepsUnchangedMembers() {
        if (!keepUnchangedMembers) return false;
        var stagesWithMembers = 0;
        for (var stage : stages) {
            if (!stage.projections().isEmpty()) stagesWithMembers++;
        }
        return stagesWithMembers <= 1;
    }

    /** The members a rebuild of the composite clears, under the composite's own shard name. */
    public List<ProjectionSource> membersToTearDown(EventDatabase database) {
        return membersToTearDown(database, null);
    }

    /**
     * The members a rebuild of the composite clears: all of them, or, when members are kept, the ones whose own
     * progress is not ahead of the composite's. A nested composite is always cleared.
     *
     * @param parent the composite's shard, with its tenant when it is rebuilt for one; null for the store-global one
     */
    public List<ProjectionSource> membersToTearDown(EventDatabase database, ShardName parent) {
        var members = allProjections();
        if (!keepsUnchangedMembers() || members.isEmpty()) return members;

        if (parent == null) parent = ShardName.compose(name(), version());
        var compositePosition = database.projectionProgressFor(parent);

        ProjectionStage stage = null;
        for (var candidate : stages) {
            if (!candidate.projections().isEmpty()) {
                stage = candidate;
                break;
            }
        }

        var toTearDown = new ArrayList<ProjectionSource>();
        for (var member : members) {
            if (member instanceof CompositeProjection) {
                toTearDown.add(member);
                continue;
            }
            var position = database.projectionProgressFor(stage.memberShardName(member, parent));
            if (position <= compositePosition) toTearDown.add(member);
        }
        return toTearDown;
    }

    // ---- shards

    /** The shard names of every member, at any depth, under the composite's own shard name. */
    public List<ShardName> constituentShardNames() {
        return constituentShardNames(null);
    }

    /**
     * The shard names of every member, at any depth, each followed by its own members when it is a composite.
     * A member carries the tenant of its composite.
     */
    public List<ShardName> constituentShardNames(ShardName parent) {
        if (parent == null) parent = ShardName.compose(name(), version());

        var names = new ArrayList<ShardName>();
        for (var stage : stages) {
            for (var projection : stage.projections()) {
                var name = stage.memberShardName(projection, parent);
                names.add(name);
                if (projection instanceof CompositeProjection nested) names.addAll(nested.constituentShardNames(name));
            }
        }
        return names;
    }

    /** Whether the composite can be replayed as a unit: it has members, and each can take part. */
    public boolean isEligibleForReplay() {
        var members = allChildren();
        if (members.isEmpty()) return false;
        for (var member : members) {
            if (!member.canParticipateInCompositeReplay()) return false;
        }
        return true;
    }

    /** @throws UnsupportedOperationException always */
    @Override
    public InlineProjection buildForInline() {
        throw new UnsupportedOperationException("Composite Projections must run asynchronously");
    }

    /**
     * What every member publishes, then what the composite declares itself, once each. The composite's own come
     * last because a store reads a projection's first published type as its state type.
     */
    @Override
    public Collection<Class<?>> publishedTypes() {
        var types = new LinkedHashSet<Class<?>>();
        for (var stage : stages) {
            for (var projection : stage.projections()) types.addAll(projection.publishedTypes());
        }
        types.addAll(super.publishedTypes());
        return List.copyOf(types);
    }

    @Override
    public SubscriptionType type() { return SubscriptionType.COMPOSITE_PROJECTION; }

    @Override
    public List<ShardName> shardNames() {
        return List.of(ShardName.compose(name(), version()));
    }

    @Override
    public Class<?> implementationType() { return getClass(); }

    @Override
    public List<AsyncShard> shards() {
        return List.of(new AsyncShard(options(), ShardRole.PROJECTION, ShardName.compose(name(), version()), this, this));
    }

    /** @throws UnsupportedOperationException always: a composite's members apply the events, in its execution */
    @Override
    public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        throw new UnsupportedOperationException();
    }

    // ---- settings that do nothing where they are

    /** A member with shard settings that have no effect, because the member runs in the composite's shard. */
    public record IgnoredMemberSettings(ProjectionSource member, List<String> settings) {
    }

    /** The members whose options change a setting only a shard of its own honors. */
    public List<IgnoredMemberSettings> membersWithIgnoredShardSettings() {
        var ignored = new ArrayList<IgnoredMemberSettings>();
        for (var member : allChildren()) {
            var settings = member.options().changedShardSettings();
            if (!settings.isEmpty()) ignored.add(new IgnoredMemberSettings(member, settings));
        }
        return ignored;
    }

    /**
     * What the daemon warns about when it first builds the composite's execution, for this composite and the
     * composites nested in it: {@link #keepUnchangedMembers()} on a composite of several stages, and each member
     * with settings that have no effect. JasperFx logs these once per composite; the module has no logger, so the
     * daemon logs what this returns.
     */
    public List<String> ignoredSettingsWarnings() {
        var warnings = new ArrayList<String>();
        if (keepUnchangedMembers && !keepsUnchangedMembers()) {
            warnings.add("Composite projection '" + name() + "' has keepUnchangedMembers turned on, but it has more than"
                + " one stage, so every member replays when it does. A member in a later stage reads the output of the"
                + " stages before it as they replay, which a member that kept its progress would not produce");
        }
        for (var ignored : membersWithIgnoredShardSettings()) {
            warnings.add("Projection '" + ignored.member().name() + "' is a member of composite projection '" + name()
                + "', which runs it in the composite's shard, so " + String.join(", ", ignored.settings())
                + " on the member's options has no effect. Set it on the composite's options instead");
        }

        for (var stage : stages) {
            for (var member : stage.projections()) {
                if (member instanceof CompositeProjection nested) warnings.addAll(nested.ignoredSettingsWarnings());
            }
        }
        return warnings;
    }

    @Override
    public String toString() {
        return "Composite projection '" + name() + "'";
    }
}
