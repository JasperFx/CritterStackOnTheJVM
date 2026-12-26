package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.BEvent;
import net.jasperfx.events.CEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.daemon.ApplyEventException;
import net.jasperfx.projections.EventProjectionSubjects.ConventionalEventProjection;
import net.jasperfx.projections.EventProjectionSubjects.EmptyEventProjection;
import net.jasperfx.projections.EventProjectionSubjects.ErrorCausingProjection;
import net.jasperfx.projections.EventProjectionSubjects.EventProjection;
import net.jasperfx.projections.EventProjectionSubjects.OverridesAndUsesConventions;
import net.jasperfx.projections.EventProjectionSubjects.OverridesApplyAsyncEventProjection;
import net.jasperfx.projections.EventProjectionSubjects.SpecialEventException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Ported from EventTests/Projections/EventProjectionTests.cs, class {@code EventProjectionTests} (JasperFx
 * v3.38.1). A conventional {@code Project} method of the C# subjects is a handler registered in the constructor
 * here, so "uses conventions" reads "registers handlers".
 */
class EventProjectionTests {
    static Stream<Supplier<EventProjection>> goodProjections() {
        return Stream.of(ConventionalEventProjection::new, OverridesApplyAsyncEventProjection::new);
    }

    @ParameterizedTest
    @MethodSource("goodProjections")
    void good_options(Supplier<EventProjection> projection) {
        projection.get().assembleAndAssertValidity();
    }

    @Test
    void bad_options() {
        var ex = assertThrows(InvalidProjectionException.class, () -> new OverridesAndUsesConventions().assembleAndAssertValidity());

        assertEquals(
            "Event projections can be written by either overriding the apply() method or by registering handlers, but not both",
            ex.getMessage());
    }

    @Test
    void apply_event_exception_wrapping() {
        var projection = new ErrorCausingProjection();
        projection.projectionExceptions().registerTransientExceptionType(SpecialEventException.class);

        assertThrows(SpecialEventException.class,
            () -> projection.apply(new FakeOperations(), List.<EventEnvelope<?>>of(Event.of(new AEvent()))));

        var ex = assertThrows(ApplyEventException.class,
            () -> projection.apply(new FakeOperations(), List.<EventEnvelope<?>>of(Event.of(new BEvent()))));

        assertInstanceOf(IllegalStateException.class, ex.getCause());

        // an event projection names itself as the projected type
        assertSame(ErrorCausingProjection.class, ex.projectedType());
        assertTrue(
            ex.getMessage().contains("(BEvent) to EventProjectionSubjects.ErrorCausingProjection: IllegalStateException: "),
            ex.getMessage());
    }

    // ---- JVM only: the two ways to write one

    @Test
    void a_projection_with_neither_an_override_nor_a_handler_is_refused() {
        var ex = assertThrows(InvalidProjectionException.class, () -> new EmptyEventProjection().assembleAndAssertValidity());

        assertTrue(ex.getMessage().contains("has no valid projection operations"), ex.getMessage());
    }

    @Test
    void a_second_handler_for_one_event_class_is_refused() {
        class Twice extends EventProjection {
            Twice() {
                project(AEvent.class, (e, operations) -> { });
                project(AEvent.class, (e, operations) -> { });
            }
        }

        assertThrows(IllegalArgumentException.class, Twice::new);
    }

    @Test
    void the_handlers_event_classes_are_the_projections_event_types() {
        var projection = new ErrorCausingProjection();

        assertEquals(List.of(AEvent.class, BEvent.class), projection.includedEventTypes());
    }

    @Test
    void an_event_with_no_handler_is_passed_over() {
        var seen = new ArrayList<Object>();
        class OnlyA extends EventProjection {
            OnlyA() {
                project(AEvent.class, (e, operations) -> seen.add(e));
            }
        }

        new OnlyA().apply(new FakeOperations(), List.<EventEnvelope<?>>of(Event.of(new BEvent()), Event.of(new AEvent())));

        assertEquals(1, seen.size());
        assertInstanceOf(AEvent.class, seen.get(0));
    }

    @Test
    void a_handler_for_an_interface_takes_every_event_that_is_one_and_an_exact_class_wins() {
        var seen = new ArrayList<String>();
        class ByRecord extends EventProjection {
            ByRecord() {
                project(Record.class, (e, operations) -> seen.add("record:" + e.getClass().getSimpleName()));
                project(BEvent.class, (e, operations) -> seen.add("exact:BEvent"));
            }
        }

        new ByRecord().apply(new FakeOperations(),
            List.<EventEnvelope<?>>of(Event.of(new AEvent()), Event.of(new BEvent()), Event.of(new CEvent())));

        assertEquals(List.of("record:AEvent", "exact:BEvent", "record:CEvent"), seen);
    }

    @Test
    void a_handler_can_take_the_event_with_its_metadata() {
        var seen = new ArrayList<Long>();
        class WithMetadata extends EventProjection {
            WithMetadata() {
                projectEvent(AEvent.class, (event, operations) -> seen.add(event.sequence()));
            }
        }

        new WithMetadata().apply(new FakeOperations(), List.<EventEnvelope<?>>of(Event.of(new AEvent()).sequence(42)));

        assertEquals(List.of(42L), seen);
    }

    @Test
    void a_create_handler_stores_what_it_makes_through_the_stores_session() {
        var stored = new ArrayList<Object>();
        class Creates extends EventProjectionBase<FakeOperations> {
            Creates() {
                super(FakeOperations.class);
                create(AEvent.class, String.class, e -> "made");
                createFromEvent(BEvent.class, Long.class, event -> event.sequence());
                create(CEvent.class, Integer.class, e -> null);
            }

            @Override
            protected void storeEntity(FakeOperations operations, Object entity) {
                stored.add(entity);
            }
        }
        var projection = new Creates();

        projection.apply(new FakeOperations(), List.<EventEnvelope<?>>of(
            Event.of(new AEvent()), Event.of(new BEvent()).sequence(7), Event.of(new CEvent())));

        assertEquals(List.of("made", 7L), stored);
        assertEquals(List.of(String.class, Long.class, Integer.class), List.copyOf(projection.publishedTypes()));
    }

    @Test
    void the_inline_form_applies_the_events_of_every_stream_in_order() {
        var seen = new ArrayList<Object>();
        class Collects extends EventProjection {
            Collects() {
                project(Record.class, (e, operations) -> seen.add(e));
            }
        }
        var a = new AEvent();
        var b = new BEvent();
        var c = new CEvent();

        new Collects().buildForInline().apply(new FakeOperations(), List.of(
            StreamAction.start(java.util.UUID.randomUUID(), Event.of(a), Event.of(b)),
            StreamAction.start(java.util.UUID.randomUUID(), Event.of(c))));

        assertEquals(List.of(a, b, c), seen);
    }

    @Test
    void it_describes_itself_as_one_shard_named_for_the_class() {
        var projection = new ConventionalEventProjection();

        assertEquals("net.jasperfx.projections.EventProjectionSubjects.ConventionalEventProjection", projection.name());
        assertEquals(SubscriptionType.EVENT_PROJECTION, projection.type());
        assertSame(ConventionalEventProjection.class, projection.implementationType());
        assertEquals(List.of(ShardName.compose(projection.name(), 1)), projection.shardNames());

        var shard = projection.shards().get(0);
        assertEquals(projection.shardNames().get(0), shard.name());
        assertSame(projection.options(), shard.options());
        assertSame(projection, shard.source());
        assertSame(projection, shard.filters());
        assertNull(projection.streamType());
    }

    @Test
    void a_session_of_another_type_is_refused() {
        class Other implements net.jasperfx.events.StorageOperations {
            @Override
            public <S, ID> net.jasperfx.events.daemon.ProjectionStorage<S, ID> fetchProjectionStorage(Class<S> documentType, String tenantId) {
                throw new UnsupportedOperationException();
            }

            @Override public boolean enableSideEffectsOnInlineProjections() { return false; }

            @Override public net.jasperfx.events.MessageSink messageSink() { throw new UnsupportedOperationException(); }

            @Override public <T> T load(Class<T> type, Object id) { throw new UnsupportedOperationException(); }

            @Override public void close() { }
        }

        assertThrows(ClassCastException.class,
            () -> new ConventionalEventProjection().apply(new Other(), List.<EventEnvelope<?>>of(Event.of(new AEvent()))));
    }
}
