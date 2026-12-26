package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.projections.EventProjectionSubjects.AppendOnlyProjection;
import net.jasperfx.projections.EventProjectionSubjects.CreatesDocumentsProjection;
import net.jasperfx.projections.EventProjectionSubjects.CreatesTwoDocumentsProjection;
import net.jasperfx.projections.EventProjectionSubjects.DocOne;
import net.jasperfx.projections.EventProjectionSubjects.DocTwo;
import net.jasperfx.projections.EventProjectionSubjects.EventProjection;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteTableData;
import net.jasperfx.projections.composite.CompositeProjection;
import net.jasperfx.projections.composite.CompositeProjectionSource;
import org.junit.jupiter.api.Test;

/**
 * Ported from EventTests/Projections/ProjectionTeardownPlanTests.cs (JasperFx v3.38.1): everything a rebuild of
 * one projection clears first. A category missing from a store fails without a sound, so every category is
 * pinned here, directly and through a composite's members.
 *
 * <p>Where the C# facts use a single-stream projection of {@code PlanDoc}, these use a multi-stream one: the
 * aggregation that is a projection source in this module. The natural-key facts use a projection that says it
 * owns a natural key ({@link OwnsNaturalKey}), since natural keys themselves are a later node's.
 *
 * <p>Left out: {@code an_opt_out_is_honoured_through_a_wrapper} and the two container-scoped wrappers of
 * {@code a_published_table_is_not_lost_inside_a_wrapper}; the JVM has no projection resolved from a container.
 */
class ProjectionTeardownPlanTests {
    static class PlanDoc {
        public UUID id;
    }

    static class PlanDocProjection extends MultiStreamProjection<PlanDoc, UUID> {
        PlanDocProjection() {
            identity(AEvent.class, e -> UUID.randomUUID());
        }

        @Override
        public PlanDoc evolve(PlanDoc snapshot, UUID id, EventEnvelope<?> event) {
            return snapshot != null ? snapshot : new PlanDoc();
        }
    }

    static class NkInstanceAggregate {
        public UUID id;
    }

    static class NkInstanceMethodProjection extends MultiStreamProjection<NkInstanceAggregate, UUID> implements OwnsNaturalKey {
        NkInstanceMethodProjection() {
            identity(AEvent.class, e -> UUID.randomUUID());
        }

        @Override
        public NkInstanceAggregate evolve(NkInstanceAggregate snapshot, UUID id, EventEnvelope<?> event) {
            return snapshot != null ? snapshot : new NkInstanceAggregate();
        }

        @Override
        public Class<?> naturalKeyAggregateType() { return NkInstanceAggregate.class; }
    }

    static class PublishesATable extends EventProjection implements PublishesTables {
        PublishesATable() {
            project(AEvent.class, (e, operations) -> { });
        }

        @Override
        public Collection<String> publishedTableNames() { return List.of("flat_table"); }
    }

    // the hand-written shape: a ProjectionBase that publishes a type and declares no rule
    static final class PublishesWithoutARule extends ProjectionBase implements JasperFxProjection {
        PublishesWithoutARule() {
            registerPublishedType(DocOne.class);
        }

        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        }
    }

    static final class BarePublisher implements JasperFxProjection, PublishesTables {
        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        }

        @Override
        public Collection<String> publishedTableNames() { return List.of("bare_table"); }
    }

    // every wrapper around a ProjectionBase adopts its options, so several wrappers share one set
    static final class PublishesATableFromProjectionBase extends ProjectionBase implements JasperFxProjection, PublishesTables {
        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        }

        @Override
        public Collection<String> publishedTableNames() { return List.of("base_table"); }
    }

    private static final class Tables extends HashMap<Class<?>, String> implements ProjectionTableResolver {
        @Override
        public String documentTableFor(Class<?> documentType) {
            return containsKey(documentType) ? get(documentType) : "doc_" + documentType.getSimpleName();
        }

        @Override
        public String naturalKeyTableFor(Class<?> aggregateType) {
            return "natural_" + aggregateType.getSimpleName();
        }
    }

    private static final String PUBLISHED_TABLE_PROJECTION_NAME = PublishesATable.class.getCanonicalName();

    private static ProjectionTeardownPlan planFor(ProjectionSource source) {
        return ProjectionTeardownPlan.of(source);
    }

    private static <T extends ProjectionBase> T assembled(Supplier<T> create) {
        var projection = create.get();
        projection.assembleAndAssertValidity();
        return projection;
    }

    private static CompositeProjection compositeOf(ProjectionSource... members) {
        var composite = new CompositeProjection("Composite");
        for (var member : members) composite.stageFor(1).add(member);
        return composite;
    }

    private static <T> Set<T> setOf(Collection<T> items) {
        var set = new HashSet<>(items);
        assertEquals(items.size(), set.size(), "an item is listed twice: " + items);
        return set;
    }

    private static List<String> names(List<ShardName> shards) {
        var names = new ArrayList<String>();
        for (var shard : shards) names.add(shard.name());
        return names;
    }

    // ---- published documents

    @Test
    void an_aggregations_document_is_a_target() {
        assertEquals(List.of(PlanDoc.class), planFor(new PlanDocProjection()).documentTypes());
    }

    @Test
    void an_event_projections_published_documents_are_targets() {
        assertEquals(
            Set.of(DocOne.class, DocTwo.class),
            setOf(planFor(assembled(CreatesTwoDocumentsProjection::new)).documentTypes()));
    }

    @Test
    void a_published_type_with_no_clean_up_rule_is_still_a_target() {
        // a store that reads only the clean-ups replays this projection onto its old rows
        var source = new CompositeProjectionSource(new PublishesWithoutARule());

        assertTrue(source.options().cleanUps().isEmpty());
        assertEquals(List.of(DocOne.class), planFor(source).documentTypes());
    }

    @Test
    void opting_out_of_published_type_teardown_is_honoured() {
        // an append-only audit table. publishedTypes() still lists the type, so sweeping it empties exactly
        // what the author excluded.
        var projection = assembled(AppendOnlyProjection::new);

        assertTrue(projection.publishedTypes().contains(DocOne.class));
        assertTrue(planFor(projection).documentTypes().isEmpty());
    }

    @Test
    void an_opt_out_still_runs_the_rules_the_author_declared() {
        var projection = assembled(AppendOnlyProjection::new);
        projection.options().deleteViewTypeOnTeardown(DocTwo.class);

        assertEquals(List.of(DocTwo.class), planFor(projection).documentTypes());
    }

    // ---- declared clean-ups

    @Test
    void declared_clean_ups_are_targets() {
        var projection = assembled(CreatesDocumentsProjection::new);
        projection.options().deleteViewTypeOnTeardown(DocTwo.class);
        projection.options().deleteDataInTableOnTeardown("reporting.totals");

        var plan = planFor(projection);

        assertEquals(Set.of(DocOne.class, DocTwo.class), setOf(plan.documentTypes()));
        assertEquals(List.of("reporting.totals"), plan.tables());
    }

    @Test
    void a_document_registered_both_ways_appears_once() {
        var projection = new PlanDocProjection();
        projection.options().deleteViewTypeOnTeardown(PlanDoc.class);

        assertEquals(List.of(PlanDoc.class), planFor(projection).documentTypes());
    }

    // ---- flat tables

    @Test
    void a_published_table_is_a_target() {
        assertEquals(List.of("flat_table"), planFor(assembled(PublishesATable::new)).tables());
    }

    @Test
    void a_published_table_is_not_lost_inside_a_wrapper() {
        // a check of the source itself for PublishesTables is false for every one of these
        var projection = new BarePublisher();

        assertEquals(List.of("bare_table"), planFor(new ProjectionWrapper(projection, ProjectionLifecycle.ASYNC)).tables());
        assertEquals(List.of("bare_table"), planFor(new CompositeProjectionSource(projection)).tables());
    }

    @Test
    void wrapping_a_published_table_more_than_once_does_not_repeat_the_rule() {
        var projection = new PublishesATableFromProjectionBase();

        new ProjectionWrapper(projection, ProjectionLifecycle.ASYNC);
        new CompositeProjectionSource(projection);

        assertEquals(List.of(new DeleteTableData("base_table")), projection.options().cleanUps());
    }

    // ---- natural keys

    @Test
    void a_natural_key_aggregate_is_a_target() {
        assertEquals(List.of(NkInstanceAggregate.class), planFor(new NkInstanceMethodProjection()).naturalKeyAggregateTypes());
    }

    @Test
    void an_aggregate_with_no_natural_key_contributes_none() {
        assertTrue(planFor(new PlanDocProjection()).naturalKeyAggregateTypes().isEmpty());
    }

    // ---- composites

    @Test
    void every_category_flows_up_from_a_composites_members() {
        var withClean = new PlanDocProjection();
        withClean.options().deleteDataInTableOnTeardown("member_table");

        var plan = planFor(compositeOf(
            withClean,
            assembled(PublishesATable::new),
            new NkInstanceMethodProjection(),
            assembled(CreatesDocumentsProjection::new)));

        assertEquals(Set.of(PlanDoc.class, NkInstanceAggregate.class, DocOne.class), setOf(plan.documentTypes()));
        assertEquals(Set.of("member_table", "flat_table"), setOf(plan.tables()));
        assertEquals(List.of(NkInstanceAggregate.class), plan.naturalKeyAggregateTypes());
    }

    @Test
    void a_composites_own_rules_apply_alongside_its_members() {
        // the composite's own options are read for more than its progress
        var composite = compositeOf(new PlanDocProjection());
        composite.options().deleteViewTypeOnTeardown(DocTwo.class);
        composite.options().deleteDataInTableOnTeardown("composite_table");

        var plan = planFor(composite);

        assertEquals(Set.of(DocTwo.class, PlanDoc.class), setOf(plan.documentTypes()));
        assertEquals(List.of("composite_table"), plan.tables());
    }

    @Test
    void a_composite_does_not_reach_past_a_members_opt_out() {
        // the composite's publishedTypes() fans out to the members, so reading it would clear this
        var composite = compositeOf(assembled(AppendOnlyProjection::new));

        assertTrue(composite.publishedTypes().contains(DocOne.class));
        assertTrue(planFor(composite).documentTypes().isEmpty());
    }

    @Test
    void members_of_a_nested_composite_are_reached() {
        var inner = new CompositeProjection("Inner");
        inner.stageFor(1).add(new PlanDocProjection());
        inner.options().deleteDataInTableOnTeardown("inner_table");

        var plan = planFor(compositeOf(inner));

        assertEquals(List.of(PlanDoc.class), plan.documentTypes());
        assertEquals(List.of("inner_table"), plan.tables());
        assertEquals(Set.of("Composite", "Inner", "PlanDoc"), setOf(names(plan.shards())));
    }

    @Test
    void a_bare_projection_member_is_covered_by_what_was_declared_at_registration() {
        var bare = new CompositeProjectionSource(new BarePublisher());
        bare.options().deleteViewTypeOnTeardown(DocTwo.class);

        assertEquals(List.of(DocTwo.class), planFor(compositeOf(bare)).documentTypes());
    }

    // ---- teardownDataOnRebuild

    @Test
    void turning_teardown_off_covers_every_data_category() {
        var natural = new NkInstanceMethodProjection();
        natural.options().deleteDataInTableOnTeardown("declared");
        natural.options().teardownDataOnRebuild(false);

        var plan = planFor(natural);

        assertTrue(plan.documentTypes().isEmpty());
        assertTrue(plan.tables().isEmpty());
        assertTrue(plan.naturalKeyAggregateTypes().isEmpty());

        var flat = assembled(PublishesATable::new);
        flat.options().teardownDataOnRebuild(false);

        assertTrue(planFor(flat).tables().isEmpty());
    }

    @Test
    void turning_teardown_off_keeps_the_progression_and_the_dead_letters() {
        // a rebuild restarts either way. Keeping the data is what the setting says, not keeping the position.
        var projection = new PlanDocProjection();
        projection.options().teardownDataOnRebuild(false);

        var plan = planFor(projection);

        assertEquals(1, plan.shards().size());
        assertEquals("PlanDoc:All", plan.shards().get(0).identity());
        assertEquals(List.of("PlanDoc"), plan.deadLetterProjectionNames());
    }

    @Test
    void a_member_can_turn_teardown_off_for_itself() {
        var kept = assembled(CreatesDocumentsProjection::new);
        kept.options().teardownDataOnRebuild(false);

        assertEquals(List.of(PlanDoc.class), planFor(compositeOf(kept, new PlanDocProjection())).documentTypes());
    }

    @Test
    void turning_teardown_off_on_a_composite_covers_its_members() {
        // a composite is rebuilt as a unit
        var composite = compositeOf(new PlanDocProjection(), assembled(PublishesATable::new));
        composite.options().teardownDataOnRebuild(false);

        var plan = planFor(composite);

        assertTrue(plan.documentTypes().isEmpty());
        assertTrue(plan.tables().isEmpty());
        assertEquals(Set.of("Composite", "PlanDoc", PUBLISHED_TABLE_PROJECTION_NAME), setOf(names(plan.shards())));
    }

    // ---- progression and dead letters

    @Test
    void the_shards_are_the_projections_own() {
        var projection = new PlanDocProjection();
        projection.version(3);

        var shards = planFor(projection).shards();

        assertEquals(1, shards.size());
        assertEquals("PlanDoc:V3:All", shards.get(0).identity());
    }

    @Test
    void a_composites_shards_include_every_member_under_the_name_its_execution_uses() {
        // a member row left at its old ceiling fails the replay's first batch as out of order
        var member = new PlanDocProjection();
        member.version(2);
        var composite = compositeOf(member);

        var shards = planFor(composite).shards();

        assertEquals(List.of("Composite:All", "PlanDoc:V2:All"), shards.stream().map(ShardName::identity).toList());
        assertEquals("Composite", shards.get(1).compositeParentName());
        assertEquals("PlanDoc:V2:All:acme", shards.get(1).forTenant("acme").identity());
    }

    @Test
    void dead_letters_are_cleared_for_a_composite_and_each_member() {
        assertEquals(
            Set.of("Composite", "PlanDoc", PUBLISHED_TABLE_PROJECTION_NAME),
            setOf(planFor(compositeOf(new PlanDocProjection(), assembled(PublishesATable::new))).deadLetterProjectionNames()));
    }

    @Test
    void the_plan_says_which_projection_it_is_for() {
        assertEquals("Composite", planFor(compositeOf()).projectionName());
    }

    // ---- resolving to the store's tables

    @Test
    void every_table_category_resolves_through_the_store() {
        var projection = new NkInstanceMethodProjection();
        projection.options().deleteDataInTableOnTeardown("declared");

        var tables = planFor(projection).resolveTables(new Tables());

        assertEquals(Set.of("doc_NkInstanceAggregate", "declared", "natural_NkInstanceAggregate"), setOf(tables));
    }

    @Test
    void a_store_can_point_a_document_type_at_an_external_providers_table() {
        var resolver = new Tables();
        resolver.put(PlanDoc.class, "ef_core_table");

        assertEquals(List.of("ef_core_table"), planFor(new PlanDocProjection()).resolveTables(resolver));
    }

    @Test
    void a_store_can_decline_a_document_type_it_does_not_own() {
        // a table that is not the store's, whose projection declares its own clean-up
        var projection = new PlanDocProjection();
        projection.options().deleteDataInTableOnTeardown("ef_core_table");
        var resolver = new Tables();
        resolver.put(PlanDoc.class, null);

        assertEquals(List.of("ef_core_table"), planFor(projection).resolveTables(resolver));
    }

    @Test
    void a_table_reached_two_ways_is_cleared_once() {
        var projection = new PlanDocProjection();
        projection.options().deleteDataInTableOnTeardown("doc_PlanDoc");

        assertEquals(List.of("doc_PlanDoc"), planFor(projection).resolveTables(new Tables()));
    }
}
