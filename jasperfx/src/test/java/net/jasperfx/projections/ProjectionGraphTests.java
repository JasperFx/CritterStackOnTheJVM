package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.UUID;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.BEvent;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.daemon.DaemonMode;
import net.jasperfx.events.daemon.ProjectionErrorAction;
import net.jasperfx.projections.EventProjectionSubjects.ConventionalEventProjection;
import net.jasperfx.projections.EventProjectionSubjects.CreatesDocumentsProjection;
import net.jasperfx.projections.EventProjectionSubjects.DocOne;
import net.jasperfx.projections.EventProjectionSubjects.EmptyEventProjection;
import net.jasperfx.projections.composite.CompositeProjection;
import org.junit.jupiter.api.Test;

/**
 * JVM only: the projection graph's registration and its reads. JasperFx's own tests of the graph go through a
 * store; the facts about names and shards are taken from what those tests expect.
 */
class ProjectionGraphTests {
    static class Trip {
        public UUID id;
    }

    static class Day {
        public UUID id;
    }

    record TripTag(UUID value) {
    }

    static class TripProjection extends MultiStreamProjection<Trip, UUID> {
        TripProjection() {
            identity(AEvent.class, e -> UUID.randomUUID());
        }

        @Override
        public Trip evolve(Trip snapshot, UUID id, EventEnvelope<?> event) {
            return snapshot != null ? snapshot : new Trip();
        }
    }

    static class DayProjection extends MultiStreamProjection<Day, UUID> {
        DayProjection() {
            identity(BEvent.class, e -> UUID.randomUUID());
        }

        @Override
        public Day evolve(Day snapshot, UUID id, EventEnvelope<?> event) {
            return snapshot != null ? snapshot : new Day();
        }
    }

    static class TaggedProjection extends MultiStreamProjection<Day, UUID> {
        TaggedProjection() {
            name("Tagged");
            identityFromTag(UUID.class);
        }

        @Override
        public Day evolve(Day snapshot, UUID id, EventEnvelope<?> event) {
            return snapshot;
        }
    }

    static class Bare implements JasperFxProjection {
        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        }
    }

    private final FakeGraph theGraph = new FakeGraph();

    private static List<String> identities(List<ShardName> names) {
        return names.stream().map(ShardName::identity).toList();
    }

    // ---- the daemon's settings and the error options

    @Test
    void it_is_the_daemons_settings_with_the_prefix_it_was_given() {
        assertEquals("tests", theGraph.otelPrefix());
        assertEquals(DaemonMode.DISABLED, theGraph.asyncMode());
    }

    @Test
    void a_continuous_run_skips_and_a_rebuild_pauses_until_a_store_says_otherwise() {
        assertTrue(theGraph.errors().skipApplyErrors());
        assertTrue(theGraph.errors().skipSerializationErrors());
        assertTrue(theGraph.errors().skipUnknownEvents());

        assertEquals(ProjectionErrorAction.PAUSE, theGraph.rebuildErrors().applyErrors());
        assertEquals(ProjectionErrorAction.PAUSE, theGraph.rebuildErrors().serializationErrors());
        assertFalse(theGraph.rebuildErrors().skipUnknownEvents());
    }

    // ---- registering

    @Test
    void a_projection_source_is_assembled_given_its_lifecycle_and_announced() {
        var projection = new TripProjection();

        theGraph.add(projection, ProjectionLifecycle.INLINE, options -> options.batchSize(77));

        assertEquals(ProjectionLifecycle.INLINE, projection.lifecycle());
        assertEquals(List.of(projection), theGraph.all());
        assertEquals(List.of(projection), theGraph.added);
        assertEquals(77, projection.options().batchSize());
        assertTrue(theGraph.isActive());
        assertFalse(theGraph.hasAnyAsyncProjections());
    }

    @Test
    void a_source_that_cannot_run_is_refused_and_not_registered() {
        assertThrows(InvalidProjectionException.class, () -> theGraph.add(new EmptyEventProjection(), ProjectionLifecycle.ASYNC));

        assertTrue(theGraph.all().isEmpty());
        assertFalse(theGraph.isActive());
    }

    @Test
    void a_bare_projection_is_wrapped_under_the_simple_name_of_its_class() {
        var bare = new Bare();

        theGraph.addProjection(bare, ProjectionLifecycle.ASYNC);

        var wrapper = (ProjectionWrapper) theGraph.all().get(0);
        assertSame(bare, wrapper.inner());
        assertEquals("Bare", wrapper.name());
        assertEquals(ProjectionLifecycle.ASYNC, wrapper.lifecycle());
        assertTrue(theGraph.hasAnyAsyncProjections());
        assertTrue(theGraph.added.isEmpty(), "only a source registered through add(...) is announced");
    }

    @Test
    void a_bare_projection_can_be_named_and_configured() {
        theGraph.addProjection(new Bare(), ProjectionLifecycle.ASYNC, "Renamed", options -> options.batchSize(9));

        var wrapper = theGraph.all().get(0);
        assertEquals("Renamed", wrapper.name());
        assertEquals(9, wrapper.options().batchSize());
    }

    @Test
    void a_lambda_is_a_projection() {
        theGraph.addProjection((operations, events) -> { }, ProjectionLifecycle.INLINE, "FromLambda", null);

        assertSame(theGraph.all().get(0), theGraph.tryFindProjection("fromlambda"));
    }

    @Test
    void a_projection_that_is_a_source_is_registered_as_itself_and_its_event_types_join_the_registry() {
        var projection = new ConventionalEventProjection();

        theGraph.addProjection(projection, ProjectionLifecycle.ASYNC, "ignored for a source", null);

        assertSame(projection, theGraph.all().get(0));
        assertEquals(ProjectionLifecycle.ASYNC, projection.lifecycle());
        assertTrue(theGraph.events.isEventTypeRegistered(AEvent.class));
    }

    @Test
    void a_bare_projection_cannot_be_live() {
        var ex = assertThrows(IllegalArgumentException.class, () -> theGraph.addProjection(new Bare(), ProjectionLifecycle.LIVE));

        assertEquals("LIVE cannot be used for a JasperFxProjection", ex.getMessage());
    }

    // ---- what is registered

    @Test
    void the_aggregates_are_found_on_their_own_and_inside_composites() {
        var trips = new TripProjection();
        var days = new DayProjection();
        var inner = new CompositeProjection("Inner");
        inner.add(days);
        var outer = new CompositeProjection("Outer");
        outer.add(inner);
        theGraph.add(trips, ProjectionLifecycle.INLINE);
        theGraph.add(outer, ProjectionLifecycle.ASYNC);

        assertEquals(List.of(Trip.class), theGraph.allAggregateTypes());
        assertSame(trips, theGraph.tryFindAggregate(Trip.class));
        assertEquals(List.of(trips, days), theGraph.allAggregateProjections());
        assertNull(theGraph.tryFindAggregate(String.class));
    }

    @Test
    void an_aggregate_that_is_a_direct_member_of_a_composite_is_found_by_its_document_type() {
        var days = new DayProjection();
        var composite = new CompositeProjection("Composite");
        composite.add(days);
        theGraph.add(composite, ProjectionLifecycle.ASYNC);

        assertSame(days, theGraph.tryFindAggregate(Day.class));
    }

    @Test
    void the_names_are_quoted_for_a_message() {
        theGraph.add(new TripProjection(), ProjectionLifecycle.INLINE);
        theGraph.subscribe(new CompositeProjection("Listener"));

        assertEquals(List.of("'Trip'", "'Listener'"), theGraph.allProjectionNames());
        assertSame(theGraph.subscriptions().get(0), theGraph.tryFindSubscription("LISTENER"));
        assertNull(theGraph.tryFindSubscription("Trip"));
        assertNull(theGraph.tryFindProjection("Listener"));
    }

    @Test
    void the_published_types_are_those_of_the_projections_that_are_kept() {
        var live = new DayProjection();
        theGraph.add(new TripProjection(), ProjectionLifecycle.INLINE);
        theGraph.add(new CreatesDocumentsProjection(), ProjectionLifecycle.ASYNC);
        theGraph.addAfterTheStoreWasBuilt(live);
        live.lifecycle(ProjectionLifecycle.LIVE);

        assertEquals(List.of(Trip.class, DocOne.class), theGraph.allPublishedTypes());
    }

    // ---- the daemon's shards

    @Test
    void the_shards_are_known_once_validity_was_asserted() {
        theGraph.add(new TripProjection(), ProjectionLifecycle.ASYNC);

        assertThrows(IllegalStateException.class, theGraph::allShards);
        assertThrows(IllegalStateException.class, () -> theGraph.tryFindAsyncShard("Trip:All"));

        theGraph.assertValidity(new Object());

        assertEquals(1, theGraph.allShards().size());
    }

    @Test
    void the_shards_are_those_of_the_async_projections_and_of_the_subscriptions() {
        var trips = new TripProjection();
        trips.version(2);
        theGraph.add(trips, ProjectionLifecycle.ASYNC);
        theGraph.add(new DayProjection(), ProjectionLifecycle.INLINE);
        theGraph.add(new CreatesDocumentsProjection(), ProjectionLifecycle.ASYNC);
        var subscription = new CompositeProjection("Listener");
        theGraph.subscribe(subscription);

        theGraph.assertValidity(new Object());

        assertEquals(
            List.of("Trip:V2:All", CreatesDocumentsProjection.class.getCanonicalName() + ":All", "Listener:All"),
            theGraph.allShards().stream().map(x -> x.name().identity()).toList());
        assertSame(trips, theGraph.tryFindAsyncShard("Trip:V2:All").source());
        assertNull(theGraph.tryFindAsyncShard("Day:All"));
        assertEquals(List.of("Trip:V2:All"), identities(theGraph.asyncShardsPublishingType(Trip.class)));
        assertTrue(theGraph.asyncShardsPublishingType(Day.class).isEmpty(), "an inline projection has no shard");
        assertEquals(List.of("Trip:V2:All"), identities(theGraph.asyncShardNamesFor(TripProjection.class)));
        assertEquals(
            List.of(CreatesDocumentsProjection.class.getCanonicalName() + ":All"),
            identities(theGraph.asyncShardNamesFor(DocOne.class)));
    }

    // RegisteredShardNamesTests.cs: the_plain_registry_lists_a_composite_as_one_startable_shard and
    // asked_for_members_a_composite_lists_its_constituents_after_itself, read off the graph where the C# facts
    // read a store
    @Test
    void the_plain_registry_lists_a_composite_as_one_startable_shard() {
        registerVoyageLogAndTheTelehealthComposite();

        assertEquals(List.of("VoyageLog:All", "TelehealthComposite:All"), identities(theGraph.registeredShardNames()));
        assertEquals(List.of("VoyageLog:All", "TelehealthComposite:All"), identities(theGraph.registeredShardNames(false)));
    }

    @Test
    void asked_for_members_a_composite_lists_its_constituents_after_itself() {
        registerVoyageLogAndTheTelehealthComposite();

        assertEquals(
            List.of("VoyageLog:All", "TelehealthComposite:All", "Trip:All", "Day:All"),
            identities(theGraph.registeredShardNames(true)));
    }

    private void registerVoyageLogAndTheTelehealthComposite() {
        theGraph.addProjection(new Bare(), ProjectionLifecycle.ASYNC, "VoyageLog", null);
        var composite = new CompositeProjection("TelehealthComposite");
        composite.add(new TripProjection());
        composite.add(new DayProjection(), 2);
        theGraph.add(composite, ProjectionLifecycle.ASYNC);
        theGraph.assertValidity(new Object());
    }

    // ---- validity

    @Test
    void two_projections_of_one_name_are_refused() {
        theGraph.add(new TripProjection(), ProjectionLifecycle.ASYNC);
        theGraph.add(new TripProjection(), ProjectionLifecycle.INLINE);

        var ex = assertThrows(DuplicateSubscriptionNamesException.class, () -> theGraph.assertValidity(new Object()));

        assertTrue(ex.getMessage().startsWith("Duplicate projection or subscription name 'Trip': "), ex.getMessage());
    }

    @Test
    void a_projection_and_a_subscription_of_one_name_are_refused() {
        theGraph.add(new TripProjection(), ProjectionLifecycle.ASYNC);
        theGraph.subscribe(new CompositeProjection("Trip"));

        assertThrows(DuplicateSubscriptionNamesException.class, () -> theGraph.assertValidity(new Object()));
    }

    @Test
    void a_projection_that_groups_by_a_tag_type_nobody_registered_is_refused() {
        theGraph.add(new TaggedProjection(), ProjectionLifecycle.ASYNC);
        theGraph.assertValidity(new Object());

        theGraph.unregisteredTagTypes.add(UUID.class);

        var ex = assertThrows(InvalidProjectionException.class, () -> theGraph.assertValidity(new Object()));
        assertTrue(ex.getMessage().contains("Projection 'Tagged' groups by identityFromTag(UUID.class)"), ex.getMessage());
        assertTrue(ex.getMessage().contains("java.util.UUID is not a registered tag type"), ex.getMessage());
    }
}
