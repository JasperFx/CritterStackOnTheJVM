package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.BEvent;
import net.jasperfx.events.CEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteDocuments;
import net.jasperfx.projections.ProjectionCleanupAction.DeleteTableData;
import org.junit.jupiter.api.Test;

/**
 * JVM only: the wrapper that makes a bare projection a projection source, and a multi-stream projection as a
 * source. JasperFx tests its {@code ProjectionWrapper} through the descriptors and a store.
 */
class ProjectionWrapperTests {
    static class Bare implements JasperFxProjection {
        final List<EventEnvelope<?>> applied = new ArrayList<>();

        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
            applied.addAll(events);
        }
    }

    @ProjectionVersion(4)
    static class Versioned extends Bare {
    }

    static class View {
    }

    static class PublishesBare extends Bare implements PublishesTypes, PublishesTables {
        @Override
        public Collection<Class<?>> publishedTypes() { return List.of(View.class); }

        @Override
        public Collection<String> publishedTableNames() { return List.of("bare_table"); }
    }

    static class BaseProjection extends ProjectionBase implements JasperFxProjection {
        BaseProjection() {
            name("Declared");
            version(6);
            includeType(AEvent.class);
            includeArchivedEvents(true);
            filterIncomingEventsOnStreamType(View.class);
            registerPublishedType(View.class);
        }

        @Override
        public void apply(StorageOperations operations, List<EventEnvelope<?>> events) {
        }
    }

    @Test
    void a_bare_projection_is_one_shard_under_its_class_name() {
        var bare = new Bare();

        var wrapper = new ProjectionWrapper(bare, ProjectionLifecycle.ASYNC);

        assertEquals("Bare", wrapper.name());
        assertEquals(1, wrapper.version());
        assertEquals(ProjectionLifecycle.ASYNC, wrapper.lifecycle());
        assertEquals(SubscriptionType.EVENT_PROJECTION, wrapper.type());
        assertSame(Bare.class, wrapper.implementationType());
        assertSame(bare, wrapper.innerProjection());
        assertEquals(List.of(ShardName.compose("Bare", 1)), wrapper.shardNames());
        assertEquals("Bare:All", wrapper.shards().get(0).name().identity());
        assertSame(wrapper.options(), wrapper.shards().get(0).options());
        assertSame(wrapper, wrapper.shards().get(0).filters());
        assertTrue(wrapper.publishedTypes().isEmpty());
    }

    @Test
    void the_version_is_read_from_the_annotation() {
        assertEquals(4, new ProjectionWrapper(new Versioned(), ProjectionLifecycle.ASYNC).version());
    }

    @Test
    void what_a_bare_projection_says_it_publishes_is_cleared_by_a_rebuild() {
        var wrapper = new ProjectionWrapper(new PublishesBare(), ProjectionLifecycle.ASYNC);

        assertEquals(
            List.of(new DeleteTableData("bare_table"), new DeleteDocuments(View.class)),
            wrapper.options().cleanUps());
        assertEquals(List.of(View.class), List.copyOf(wrapper.publishedTypes()));
    }

    @Test
    void a_projection_base_hands_the_wrapper_what_its_author_declared() {
        var projection = new BaseProjection();

        var wrapper = new ProjectionWrapper(projection, ProjectionLifecycle.INLINE);

        assertEquals("Declared", wrapper.name());
        assertEquals(6, wrapper.version());
        assertSame(projection.options(), wrapper.options());
        assertEquals(List.of(AEvent.class), wrapper.includedEventTypes());
        assertTrue(wrapper.includeArchivedEvents());
        assertSame(View.class, wrapper.streamType());
        assertEquals(List.of(View.class), List.copyOf(wrapper.publishedTypes()));
        assertEquals(ProjectionLifecycle.INLINE, wrapper.lifecycle());
        assertEquals("Declared:V6:All", wrapper.shardNames().get(0).identity());
    }

    @Test
    void the_inline_form_hands_the_projection_the_events_of_every_stream_in_order() {
        var bare = new Bare();
        var wrapper = new ProjectionWrapper(bare, ProjectionLifecycle.INLINE);
        var a = Event.of(new AEvent());
        var b = Event.of(new BEvent());
        var c = Event.of(new CEvent());

        wrapper.buildForInline().apply(new FakeOperations(), List.of(
            StreamAction.start(UUID.randomUUID(), a, b), StreamAction.start(UUID.randomUUID(), c)));

        assertEquals(List.of(a, b, c), bare.applied);
    }

    @Test
    void it_names_itself_with_what_it_wraps() {
        var bare = new Bare();

        assertEquals(bare + ", name: Bare, version: 1", new ProjectionWrapper(bare, ProjectionLifecycle.ASYNC).toString());
    }

    // ---- a multi-stream projection as a source

    static class Trip {
        public UUID id;
    }

    @ProjectionVersion(3)
    static class VersionedTrip {
        public UUID id;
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

    static class VersionedTripProjection extends MultiStreamProjection<VersionedTrip, UUID> {
        VersionedTripProjection() {
            identity(AEvent.class, e -> UUID.randomUUID());
        }

        @Override
        public VersionedTrip evolve(VersionedTrip snapshot, UUID id, EventEnvelope<?> event) {
            return snapshot;
        }
    }

    @Test
    void a_multi_stream_projection_is_a_source_of_one_shard_that_publishes_its_document() {
        var projection = new TripProjection();

        assertEquals(SubscriptionType.MULTI_STREAM_PROJECTION, projection.type());
        assertSame(TripProjection.class, projection.implementationType());
        assertEquals(List.of(Trip.class), List.copyOf(projection.publishedTypes()));
        assertEquals(List.of(new DeleteDocuments(Trip.class)), projection.options().cleanUps());
        assertEquals(List.of(Trip.class), List.copyOf(projection.options().storageTypes()));
        assertSame(projection, projection.buildForInline());

        var shard = projection.shards().get(0);
        assertEquals("Trip:All", shard.name().identity());
        assertSame(projection, shard.source());
        assertSame(projection, shard.filters());
        assertSame(projection.options(), shard.options());
    }

    @Test
    void the_version_of_an_aggregation_is_read_from_its_document_class() {
        var projection = new VersionedTripProjection();

        assertEquals(3, projection.version());
        assertEquals("VersionedTrip:V3:All", projection.shardNames().get(0).identity());
    }
}
