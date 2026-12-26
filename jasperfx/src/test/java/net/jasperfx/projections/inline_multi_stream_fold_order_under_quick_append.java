package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.grouping.FanoutMode;
import org.junit.jupiter.api.Test;

/**
 * EventTests/Projections/inline_multi_stream_fold_order_under_quick_append.cs (JasperFx v3.38.1): under the quick
 * append the events of a save have no sequence yet when an inline projection folds them, so they fold in the
 * order they were appended in.
 *
 * <p>{@code clone_carries_the_inline_ordinal_of_its_source} reads the ordinal through an internal interface in
 * .NET. Here the ordinal is not readable from outside the events package, so the fact is shown by what it is for:
 * the copy folds right behind its source.
 */
class inline_multi_stream_fold_order_under_quick_append {
    record A(String label) {}
    record B(String label) {}
    record C(String label) {}
    static final class LabelView {}

    private static Event<?> labeled(Object data) {
        return Event.of(data).streamId(UUID.randomUUID()).tenantId("foo");
    }

    private static String label(EventEnvelope<?> e) {
        return switch (e.data()) {
            case A x -> x.label();
            case B x -> x.label();
            case C x -> x.label();
            default -> throw new IllegalArgumentException();
        };
    }

    private static List<String> foldInline(LabelingProjection projection, StreamAction... streams) {
        for (var stream : streams) stream.tenantId("foo");
        var operations = new FakeOperations().with(LabelView.class, new FakeStorage<LabelView, String>());
        projection.apply(operations, List.of(streams));
        return projection.folded;
    }

    abstract static class LabelingProjection extends MultiStreamProjection<LabelView, String> {
        final List<String> folded = new ArrayList<>();

        @Override
        public LabelView evolve(LabelView snapshot, String id, EventEnvelope<?> e) {
            folded.add(label(e));
            return snapshot != null ? snapshot : new LabelView();
        }
    }

    static final class OneIdentityRulePerEventType extends LabelingProjection {
        OneIdentityRulePerEventType() {
            identity(A.class, x -> "all");
            identity(B.class, x -> "all");
        }
    }

    static final class CustomGroupingProjection extends LabelingProjection {
        CustomGroupingProjection(Function<List<EventEnvelope<?>>, List<EventEnvelope<?>>> group) {
            customGrouping((session, events, grouping) -> {
                for (var e : group.apply(events)) grouping.addEvent("all", e);
            });
        }
    }

    static final class FanningOut extends LabelingProjection {
        FanningOut() {
            identity(A.class, x -> "all");
            identity(B.class, x -> "all");
            identity(C.class, x -> "all");
            fanOut(A.class, x -> List.of(new C(x.label() + "-child")), FanoutMode.AFTER_GROUPING);
        }
    }

    @Test
    void the_events_of_one_save_fold_in_append_order() {
        var first = StreamAction.start(UUID.randomUUID(), labeled(new A("a1")), labeled(new B("b1")), labeled(new A("a2")));
        var second = StreamAction.start(UUID.randomUUID(), labeled(new B("b2")), labeled(new A("a3")));

        var folded = foldInline(new OneIdentityRulePerEventType(), first, second);

        // without the order of the save, the two rules would give a1, a2, a3, b1, b2
        assertEquals(List.of("a1", "b1", "a2", "b2", "a3"), folded);
    }

    @Test
    void a_new_event_added_before_the_save_folds_first() {
        var stream = StreamAction.start(UUID.randomUUID(), labeled(new A("a")), labeled(new B("b")));

        var folded = foldInline(new CustomGroupingProjection(events ->
                List.of(labeled(new C("c")), events.get(0), events.get(1))), stream);

        assertEquals(List.of("c", "a", "b"), folded);
    }

    @Test
    void a_new_event_added_after_the_save_folds_first_as_it_does_in_the_daemon() {
        var stream = StreamAction.start(UUID.randomUUID(), labeled(new A("a")), labeled(new B("b")));

        var folded = foldInline(new CustomGroupingProjection(events ->
                List.of(events.get(1), events.get(0), labeled(new C("c")))), stream);

        // an event the grouping made has no place in the save, and sorts ahead of those that have, as an event
        // with no sequence sorts ahead in the daemon
        assertEquals(List.of("c", "a", "b"), folded);
    }

    @Test
    void an_event_made_with_WithData_folds_right_behind_its_source() {
        var stream = StreamAction.start(UUID.randomUUID(), labeled(new A("a")), labeled(new B("b")));

        var folded = foldInline(new CustomGroupingProjection(events ->
                List.of(events.get(1), events.get(0), ((Event<?>) events.get(0)).withData(new C("c")))), stream);

        assertEquals(List.of("a", "c", "b"), folded);
    }

    @Test
    void a_fan_out_folds_each_child_right_behind_its_parent() {
        var stream = StreamAction.start(UUID.randomUUID(),
                labeled(new B("b1")), labeled(new A("a1")), labeled(new B("b2")), labeled(new A("a2")));

        var folded = foldInline(new FanningOut(), stream);

        assertEquals(List.of("b1", "a1", "a1-child", "b2", "a2", "a2-child"), folded);
    }

    @Test
    void clone_carries_the_inline_ordinal_of_its_source() {
        var first = labeled(new A("a"));
        var second = labeled(new B("b"));
        EventSlice.markInlineOrder(List.of(first, second));

        var clone = first.withData(new C("c"));

        var slice = new EventSlice<LabelView, String>("all", "foo", List.of(second, first, clone));
        slice.applyFanOutRules(List.of());

        // the copy has its source's place in the save: behind it, ahead of the event appended after it
        assertEquals(List.of("a", "c", "b"), slice.events().stream().map(e -> label(e)).toList());
    }

    @Test
    void known_sequences_keep_insertion_order_between_equal_sequences() {
        var a = labeled(new A("a")).sequence(1);
        var b = labeled(new B("b")).sequence(2);
        EventSlice.markInlineOrder(List.of(a, b));
        var c = labeled(new C("c")).sequence(1);

        var slice = new EventSlice<LabelView, String>("all", "foo", List.of(a, c, b));
        slice.applyFanOutRules(List.of());
        assertEquals(List.of("a", "c", "b"), slice.events().stream().map(e -> label(e)).toList());

        var copiedLater = labeled(new C("c")).sequence(2);
        slice = new EventSlice<>("all", "foo", List.of(b, copiedLater, a));
        slice.applyFanOutRules(List.of());
        assertEquals(List.of("a", "b", "c"), slice.events().stream().map(e -> label(e)).toList());
    }
}
