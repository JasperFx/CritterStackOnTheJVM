package net.jasperfx.projections;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteDocuments;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteTableData;
import net.jasperfx.projections.composite.CompositeProjection;

/**
 * Everything a rebuild of one projection has to clear first, in terms no store owns. The plan says what; the
 * store owns the SQL, the transaction, any existence guard and the tenant scoping. JasperFx's
 * {@code ProjectionTeardownPlan}.
 *
 * <p>A category left out fails without a sound: the progress row is deleted, so the rebuild starts from zero
 * and replays onto the previous run's rows. So a plan holds every category:
 * <ul>
 *   <li><b>Document types</b> are the projection's {@link AsyncOptions#cleanUps() clean-ups} and its published
 *       types, unless the projection turned {@link AsyncOptions#deletePublishedTypesOnTeardown()} off. A composite
 *       contributes its own clean-ups and leaves its published types to its members, because a composite's
 *       published types are its members' and would reach past a member's own opt-out.</li>
 *   <li><b>{@link AsyncOptions#teardownDataOnRebuild()} governs every data category.</b> On a composite it covers
 *       the members too: a composite is rebuilt as a unit. A member can still opt out alone.</li>
 *   <li>{@link #shards()} and {@link #deadLetterProjectionNames()} are not data and are listed whatever the
 *       settings: a rebuild restarts them either way.</li>
 * </ul>
 */
public final class ProjectionTeardownPlan {
    private final String projectionName;
    private final List<Class<?>> documentTypes = new ArrayList<>();
    private final List<Class<?>> naturalKeyAggregateTypes = new ArrayList<>();
    private final List<ShardName> shards = new ArrayList<>();
    private final List<String> tables = new ArrayList<>();

    private ProjectionTeardownPlan(String projectionName) {
        this.projectionName = projectionName;
    }

    /** The plan for rebuilding the source, walking a composite's members at any depth. */
    public static ProjectionTeardownPlan of(ProjectionSource source) {
        var plan = new ProjectionTeardownPlan(source.name());
        plan.collectShards(source);
        plan.collectData(source);
        return plan;
    }

    /** The projection this plan was built for. */
    public String projectionName() { return projectionName; }

    /**
     * Document types to delete. A store that clears documents by type reads this; any other goes through
     * {@link #resolveTables}.
     */
    public List<Class<?>> documentTypes() { return Collections.unmodifiableList(documentTypes); }

    /** Tables named outright, by a clean-up of a table's data or by {@link PublishesTables}. */
    public List<String> tables() { return Collections.unmodifiableList(tables); }

    /** The aggregate types whose natural key lookup table has to go too, so that the rebuild fills it again. */
    public List<Class<?>> naturalKeyAggregateTypes() { return Collections.unmodifiableList(naturalKeyAggregateTypes); }

    /**
     * The store-global shards whose progress rows to clear: the projection's own, then a composite's members
     * under the names their executions use. A member left at its old ceiling fails the replay's first batch as
     * out of order. Under per-tenant partitioning each one also has a row per tenant, reached with
     * {@link ShardName#forTenant}.
     */
    public List<ShardName> shards() { return Collections.unmodifiableList(shards); }

    /** The projections whose dead letters to clear, because the replay processes those events again. */
    public List<String> deadLetterProjectionNames() {
        var names = new LinkedHashSet<String>();
        for (var shard : shards) names.add(shard.name());
        return List.copyOf(names);
    }

    /**
     * Every table to clear, each once, with the store's own answers filled in. A duplicate is dropped only when
     * the spelling is the same: deleting a table twice is harmless, and skipping one is not.
     */
    public List<String> resolveTables(ProjectionTableResolver resolver) {
        var resolved = new LinkedHashSet<String>();
        for (var documentType : documentTypes) {
            var table = resolver.documentTableFor(documentType);
            if (table != null) resolved.add(table);
        }
        resolved.addAll(tables);
        for (var aggregateType : naturalKeyAggregateTypes) resolved.add(resolver.naturalKeyTableFor(aggregateType));
        return List.copyOf(resolved);
    }

    private void collectShards(ProjectionSource source) {
        for (var shard : source.shards()) {
            addTo(shards, shard.name());
            if (source instanceof CompositeProjection composite) {
                for (var member : composite.constituentShardNames(shard.name())) addTo(shards, member);
            }
        }
    }

    private void collectData(ProjectionSource source) {
        if (!source.options().teardownDataOnRebuild()) return;

        for (var cleanUp : source.options().cleanUps()) {
            switch (cleanUp) {
                case DeleteDocuments documents -> addTo(documentTypes, documents.documentType());
                case DeleteTableData tableData -> addTo(tables, tableData.tableIdentifier());
            }
        }

        var composite = source instanceof CompositeProjection found ? found : null;
        if (composite == null && source.options().deletePublishedTypesOnTeardown()) {
            for (var documentType : source.publishedTypes()) addTo(documentTypes, documentType);
        }

        if (source instanceof PublishesTables publisher) {
            for (var table : publisher.publishedTableNames()) addTo(tables, table);
        }

        if (source instanceof OwnsNaturalKey owner && owner.naturalKeyAggregateType() != null) {
            addTo(naturalKeyAggregateTypes, owner.naturalKeyAggregateType());
        }

        if (composite != null) {
            for (var member : composite.allProjections()) collectData(member);
        }
    }

    private static <T> void addTo(List<T> list, T item) {
        if (!list.contains(item)) list.add(item);
    }
}
