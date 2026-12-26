package net.jasperfx.projections.composite;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import net.jasperfx.projections.ProjectionSource;
import net.jasperfx.projections.ShardName;

/**
 * One stage of a composite projection: the members that run side by side on a page of events. A later stage
 * sees what the earlier ones wrote. JasperFx's {@code ProjectionStage}; the stage's running form is the
 * daemon's.
 */
public final class ProjectionStage {
    private final int order;
    private final List<ProjectionSource> projections = new ArrayList<>();

    public ProjectionStage(int order) {
        this.order = order;
    }

    /** The stage's number, from 1. */
    public int order() { return order; }

    public void add(ProjectionSource projection) {
        projections.add(Objects.requireNonNull(projection, "projection"));
    }

    public List<ProjectionSource> projections() { return Collections.unmodifiableList(projections); }

    /**
     * The shard name a member's progress is kept under: the member's own name and version, the composite's
     * tenant, and the composite's name and this stage's number as what a monitor groups by.
     */
    public ShardName memberShardName(ProjectionSource projection, ShardName parent) {
        // the member takes the tenant of its composite: without it every tenant's member writes one row
        return ShardName.compose(projection.name(), ShardName.ALL, parent.tenantId(), projection.version())
            .forCompositeStage(order, parent.name());
    }
}
