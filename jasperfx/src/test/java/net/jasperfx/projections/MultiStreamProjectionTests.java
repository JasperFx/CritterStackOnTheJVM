package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.daemon.AggregationScope;
import net.jasperfx.events.grouping.FanoutMode;
import net.jasperfx.events.grouping.SliceGroup;
import net.jasperfx.events.grouping.TenancyGrouping;
import net.jasperfx.projections.DayEvents.Day;
import net.jasperfx.projections.DayEvents.DayEvent;
import net.jasperfx.projections.DayEvents.Direction;
import net.jasperfx.projections.DayEvents.Movement;
import net.jasperfx.projections.DayEvents.Stop;
import net.jasperfx.projections.DayEvents.Travel;
import net.jasperfx.projections.DayEvents.TripEnded;
import net.jasperfx.projections.DayEvents.TripStarted;
import org.junit.jupiter.api.Test;

/**
 * EventTests/Projections/MultiStreamProjectionTests.cs (JasperFx v3.38.1). The .NET projections apply their events
 * through conventional {@code Apply} methods; here each overrides {@code evolve}, the form plain Java has.
 * {@code good_slicer_no_methods} is the projection with rules and nothing that applies an event.
 */
class MultiStreamProjectionTests {
    static Day applyDayEvent(Day snapshot, int id, EventEnvelope<?> event) {
        var day = snapshot != null ? snapshot : new Day();
        day.id = id;
        switch (event.data()) {
            case TripStarted e -> day.started++;
            case TripEnded e -> day.ended++;
            case Movement e -> {
                switch (e.direction()) {
                    case EAST -> day.east += e.distance();
                    case NORTH -> day.north += e.distance();
                    case SOUTH -> day.south += e.distance();
                    case WEST -> day.west += e.distance();
                }
            }
            case Stop e -> day.stops++;
            default -> { }
        }
        return day;
    }

    static class UsesCustomSlicerDayProjection extends MultiStreamProjection<Day, Integer> {
        UsesCustomSlicerDayProjection() {
            customGrouping((session, events, grouping) -> { });
        }

        @Override public Day evolve(Day snapshot, Integer id, EventEnvelope<?> event) { return applyDayEvent(snapshot, id, event); }
    }

    static class NoSlicerDayProjection extends MultiStreamProjection<Day, Integer> {
        @Override public Day evolve(Day snapshot, Integer id, EventEnvelope<?> event) { return applyDayEvent(snapshot, id, event); }
    }

    static class DayProjection extends MultiStreamProjection<Day, Integer> {
        DayProjection() {
            identity(DayEvent.class, DayEvent::day);
            fanOut(Travel.class, Travel::movements);
            fanOutEvent(Travel.class, x -> x.data().stops());

            name("Day");
            options().cacheLimitPerTenant(1000);
            options().batchSize(5000);
        }

        @Override public Day evolve(Day snapshot, Integer id, EventEnvelope<?> event) { return applyDayEvent(snapshot, id, event); }
    }

    static class SlicesButNoMethodsDayProjection extends MultiStreamProjection<Day, Integer> {
        SlicesButNoMethodsDayProjection() {
            identity(DayEvent.class, DayEvent::day);
            fanOut(Travel.class, Travel::movements);
            fanOutEvent(Travel.class, x -> x.data().stops());

            name("Day");
            options().cacheLimitPerTenant(1000);
            options().batchSize(5000);
        }
    }

    @Test
    void all_good_projection() {
        new DayProjection().assembleAndAssertValidity();
    }

    @Test
    void throw_invalid_projection_if_no_slicing() {
        var invalid = assertThrows(InvalidProjectionException.class, () -> new NoSlicerDayProjection().assembleAndAssertValidity());
        assertTrue(invalid.getMessage().contains("is a multi-stream projection, but has no defined event slicing rules."),
                invalid.getMessage());
    }

    @Test
    void all_good_with_custom_slicer() {
        new UsesCustomSlicerDayProjection().assembleAndAssertValidity();
    }

    @Test
    void good_slicer_no_methods() {
        var invalid = assertThrows(InvalidProjectionException.class,
                () -> new SlicesButNoMethodsDayProjection().assembleAndAssertValidity());
        assertTrue(invalid.getMessage().contains("applies no events: override one of evolve, evolveAsync or determineAction"),
                invalid.getMessage());
    }

    // ---- JVM only: what the projection says about itself

    /** JVM only: the types come from the declaration, and the name defaults to the document's. */
    @Test
    void the_document_and_identity_types_are_read_from_the_declaration() {
        var projection = new NoSlicerDayProjection();

        assertEquals(Day.class, projection.aggregateType());
        assertEquals(Integer.class, projection.identityType());
        assertEquals("Day", projection.name());
        assertEquals(AggregationScope.MULTI_STREAM, projection.scope());
        assertEquals(TenancyGrouping.RESPECT_TENANT, projection.tenancyGrouping());
        assertEquals(List.of(new ShardName("Day", "All", 1)), projection.shardNames());
    }

    /** JVM only: a projection whose declaration does not name the types hands the classes to the constructor. */
    @Test
    void a_generic_projection_takes_the_classes() {
        class Generic<T> extends MultiStreamProjection<T, String> {
            Generic(Class<T> type) {
                super(type, String.class);
                customGrouping((session, events, grouping) -> { });
            }

            @Override public T evolve(T snapshot, String id, EventEnvelope<?> event) { return snapshot; }
        }

        var projection = new Generic<>(Day.class);
        assertEquals(Day.class, projection.aggregateType());
        assertEquals(String.class, projection.identityType());
        projection.assembleAndAssertValidity();
    }

    /** JVM only: exactly one of the methods that apply events may be overridden. */
    @Test
    void two_ways_of_applying_events_are_refused() {
        class Both extends MultiStreamProjection<Day, Integer> {
            Both() {
                identity(DayEvent.class, DayEvent::day);
            }

            @Override public Day evolve(Day snapshot, Integer id, EventEnvelope<?> event) { return snapshot; }

            @Override
            public CompletionStage<Day> evolveAsync(Day snapshot, Integer id, ProjectionSession session, EventEnvelope<?> event) {
                return CompletableFuture.completedFuture(snapshot);
            }
        }

        var invalid = assertThrows(InvalidProjectionException.class, () -> new Both().assembleAndAssertValidity());
        assertTrue(invalid.getMessage().startsWith("Only one of these methods can be overridden"), invalid.getMessage());
    }

    /** JVM only: the event set is the declared types and the fan-out sources; rules alone declare none. */
    @Test
    void the_event_filter_is_what_the_projection_declares() {
        var projection = new DayProjection();
        projection.assembleAndAssertValidity();

        // fanOut includes the type it fans out; the identity rule on an interface declares no event type
        assertEquals(List.of(Travel.class), projection.allEventTypes());

        // the set is worked out once, so what is declared is declared before the projection is registered
        var declaring = new DayProjection();
        declaring.includeType(TripStarted.class);
        declaring.deleteEvent(TripEnded.class);
        declaring.assembleAndAssertValidity();

        assertEquals(3, declaring.allEventTypes().size());
        assertTrue(declaring.allEventTypes().containsAll(List.of(Travel.class, TripStarted.class, TripEnded.class)));
        assertTrue(declaring.appliesTo(List.of(TripEnded.class)));
        assertFalse(declaring.appliesTo(List.of(String.class)));
    }

    /** JVM only: a projection that declares no event type takes every event. */
    @Test
    void a_projection_that_declares_no_types_applies_to_everything() {
        var projection = new UsesCustomSlicerDayProjection();
        projection.assembleAndAssertValidity();

        assertTrue(projection.allEventTypes().isEmpty());
        assertTrue(projection.appliesTo(List.of(String.class)));
    }

    // ---- JVM only: slicing and the inline pass

    private static Event<?> tripEvent(String tenantId, Object data, long sequence) {
        return Event.of(data).tenantId(tenantId).streamId(UUID.randomUUID()).sequence(sequence);
    }

    private static Travel travel(int day) {
        return new Travel(day,
                List.of(new Movement(Direction.NORTH, 10), new Movement(Direction.EAST, 4), new Movement(Direction.NORTH, 2.5)),
                List.of(new Stop("TX", 15), new Stop("OK", 20)));
    }

    /** JVM only: the events of a save are grouped by tenant, then by the rules, and fanned out within each slice. */
    @Test
    void slices_by_tenant_then_by_day_and_fans_out() {
        var projection = new DayProjection();
        projection.assembleAndAssertValidity();

        var events = new ArrayList<EventEnvelope<?>>(List.of(
                tripEvent("red", new TripStarted(1), 1),
                tripEvent("red", travel(1), 2),
                tripEvent("blue", new TripStarted(1), 3),
                tripEvent("red", new TripEnded(2, "TX"), 4)));

        var groups = projection.buildSlicer(null).slice(events);
        assertEquals(2, groups.size());

        @SuppressWarnings("unchecked") var red = (SliceGroup<Day, Integer>) groups.get(0);
        @SuppressWarnings("unchecked") var blue = (SliceGroup<Day, Integer>) groups.get(1);
        assertEquals("red", red.tenantId());
        assertEquals("blue", blue.tenantId());

        assertEquals(List.of(1, 2), red.slices().stream().map(s -> s.id()).toList());
        var dayOne = red.findSlice(1).events().stream().map(e -> e.data().getClass().getSimpleName()).toList();
        assertEquals(List.of("TripStarted", "Travel", "Stop", "Stop", "Movement", "Movement", "Movement"), dayOne);
        assertEquals(1, blue.findSlice(1).count());
    }

    /** JVM only: an inline pass loads each tenant's documents once, applies each slice and stores the result. */
    @Test
    void an_inline_pass_applies_each_slice_and_stores_the_document() {
        var projection = new DayProjection();
        projection.assembleAndAssertValidity();

        var storage = new FakeStorage<Day, Integer>(day -> day.id, (day, id) -> day.id = id);
        var existing = new Day();
        existing.id = 1;
        existing.started = 5;
        storage.documents.put(1, existing);
        var operations = new FakeOperations().with(Day.class, storage);

        var stream = StreamAction.start(UUID.randomUUID(),
                tripEvent("red", new TripStarted(1), 0), tripEvent("red", travel(1), 0), tripEvent("red", new TripStarted(2), 0)).tenantId("red");

        projection.apply(operations, List.of(stream));

        assertEquals(List.of("red"), operations.storageTenants);
        assertEquals(List.of(1, 2), storage.loadedIds);
        assertEquals(List.of("store 1 in red", "store 2 in red"), storage.calls);

        var dayOne = storage.documents.get(1);
        assertSame(existing, dayOne);
        assertEquals(6, dayOne.started);
        assertEquals(12.5, dayOne.north);
        assertEquals(4, dayOne.east);
        assertEquals(2, dayOne.stops);
        assertEquals(1, storage.documents.get(2).started);
        assertEquals(2, storage.documents.get(2).id);
    }

    /** JVM only: an event of a delete type removes a stored document and leaves a missing one alone. */
    @Test
    void a_delete_event_deletes_the_document_inline() {
        class Deleting extends DayProjection {
            Deleting() {
                deleteEvent(TripEnded.class);
            }
        }

        var projection = new Deleting();
        projection.assembleAndAssertValidity();

        var storage = new FakeStorage<Day, Integer>(day -> day.id, (day, id) -> day.id = id);
        storage.documents.put(1, new Day());
        var operations = new FakeOperations().with(Day.class, storage);

        var stream = StreamAction.start(UUID.randomUUID(),
                tripEvent("red", new TripEnded(1, "TX"), 0), tripEvent("red", new TripEnded(2, "OK"), 0)).tenantId("red");
        projection.apply(operations, List.of(stream));

        assertEquals(List.of("delete 1 in red"), storage.calls);
        assertEquals(Map.of(), storage.documents);
    }

    /** JVM only: a failure applying an event names the event and the document type; a transient one goes up as it is. */
    @Test
    void a_failing_event_is_wrapped_with_the_event_it_failed_on() {
        class Failing extends MultiStreamProjection<Day, Integer> {
            Failing() {
                identity(DayEvent.class, DayEvent::day);
            }

            @Override
            public Day evolve(Day snapshot, Integer id, EventEnvelope<?> event) {
                throw new IllegalStateException("boom");
            }
        }

        var projection = new Failing();
        var event = tripEvent("red", new TripStarted(1), 7);
        var failure = assertThrows(net.jasperfx.events.daemon.ApplyEventException.class,
                () -> projection.determineAction(null, null, 1, new FakeStorage<>(), List.of(event)));
        assertSame(event, failure.event());
        assertEquals("boom", failure.getCause().getMessage());
    }

    /** JVM only: rolling up by tenant makes the tenant the identity, and needs an identity a tenant id fits. */
    @Test
    void rolling_up_by_tenant_needs_a_string_identity() {
        class ByTenant extends MultiStreamProjection<Day, String> {
            ByTenant() {
                rollUpByTenant();
            }

            @Override public Day evolve(Day snapshot, String id, EventEnvelope<?> event) { return snapshot != null ? snapshot : new Day(); }
        }

        var projection = new ByTenant();
        projection.assembleAndAssertValidity();
        assertEquals(TenancyGrouping.ROLL_UP_BY_TENANT, projection.tenancyGrouping());

        var groups = projection.buildSlicer(null).slice(new ArrayList<>(List.of(
                tripEvent("red", new TripStarted(1), 1), tripEvent("blue", new TripStarted(1), 2), tripEvent("red", new TripStarted(2), 3))));
        @SuppressWarnings("unchecked") var group = (SliceGroup<Day, String>) groups.get(0);
        assertEquals(1, groups.size());
        assertEquals(List.of("red", "blue"), group.slices().stream().map(s -> s.id()).toList());
        assertEquals(2, group.findSlice("red").count());

        var refused = assertThrows(IllegalStateException.class, () -> new DayProjection().rollUpByTenant());
        assertEquals("Rolling up by Tenant Id requires the identity type to be string or a value type whose 'simple' type is string",
                refused.getMessage());
    }

    /** JVM only: a fan-out before grouping lets a rule group the children themselves. */
    @Test
    void a_fan_out_before_grouping_groups_the_children() {
        class ByDirection extends MultiStreamProjection<Day, String> {
            ByDirection() {
                fanOut(Travel.class, Travel::movements, FanoutMode.BEFORE_GROUPING);
                identity(Movement.class, m -> m.direction().name());
            }

            @Override public Day evolve(Day snapshot, String id, EventEnvelope<?> event) { return snapshot != null ? snapshot : new Day(); }
        }

        var projection = new ByDirection();
        projection.assembleAndAssertValidity();

        var groups = projection.buildSlicer(null).slice(new ArrayList<>(List.of(tripEvent("red", travel(1), 1))));
        @SuppressWarnings("unchecked") var group = (SliceGroup<Day, String>) groups.get(0);

        assertEquals(List.of("NORTH", "EAST"), group.slices().stream().map(s -> s.id()).toList());
        // both children of the one parent that went north are in the slice: they share the parent's id and are
        // still two events
        assertEquals(List.of(10.0, 2.5),
                group.findSlice("NORTH").events().stream().map(e -> ((Movement) e.data()).distance()).toList());
    }
}
