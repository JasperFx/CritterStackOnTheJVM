package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.AggregateEventSlice;
import net.jasperfx.events.BEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.LetterEvents.User;
import net.jasperfx.events.MessageMetadata;
import net.jasperfx.events.ProjectionDeleted;
import net.jasperfx.events.References;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.Updated;
import net.jasperfx.events.daemon.ActionType;
import net.jasperfx.events.grouping.FanoutMode;
import net.jasperfx.projections.FakeOperations.RecordingSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * EventTests/Projections/SideEffectMessageMetadataTests.cs (JasperFx v3.38.1): which metadata a message published
 * from a slice's side effects carries.
 *
 * <p>The inline facts that .NET runs on a single-stream projection run here on a multi-stream projection that
 * puts a stream's events in one slice: the inline pass of a single-stream projection is the store's, not the
 * model's. {@code inline_single_stream_publishes_with_the_metadata_of_each_streams_events} is left to it.
 */
class SideEffectMessageMetadataTests {
    record ShipOrder(String name) {}
    record SliceEvent(UUID sliceId) {}
    record ChildEvent(UUID sliceId) {}
    static final class MyAggregate {}

    private final RecordingBatch theBatch = new RecordingBatch();

    private static Event<?> eventWith(String correlationId) {
        return eventWith(correlationId, null, "foo");
    }

    private static Event<?> eventWith(String correlationId, String causationId, String tenantId) {
        return Event.of(new AEvent()).streamId(UUID.randomUUID()).tenantId(tenantId)
                .correlationId(correlationId).causationId(causationId);
    }

    private void publishFromSliceWith(EventEnvelope<?>... events) {
        publishFrom(new EventSlice<>(UUID.randomUUID(), "foo", List.of(events)));
    }

    private void publishFrom(EventSlice<User, UUID> slice) {
        slice.publishMessage(new ShipOrder("first"));
        slice.publishMessages(theBatch);
    }

    private static Event<?> standInEvent(String standIn) {
        var user = new User("Beast", "Hank McCoy");
        return switch (standIn) {
            case "reference" -> Event.of(new References<>(user));
            case "updated" -> new Updated<>("foo", user, ActionType.STORE).toEvent();
            case "deleted" -> new ProjectionDeleted<>(User.class, UUID.randomUUID(), "foo").toEvent();
            default -> throw new IllegalArgumentException(standIn);
        };
    }

    private void assertTenantAlone() {
        assertTrue(theBatch.publishedWithMetadata.isEmpty());
        assertEquals(1, theBatch.publishedWithTenantOnly.size());
        assertEquals("foo", theBatch.publishedWithTenantOnly.get(0).tenantId());
    }

    @Test
    void events_that_agree_give_the_message_their_correlation() {
        publishFromSliceWith(eventWith("flow-A"), eventWith("flow-A"));

        assertTrue(theBatch.publishedWithTenantOnly.isEmpty());
        assertEquals(1, theBatch.publishedWithMetadata.size());
        var metadata = theBatch.publishedWithMetadata.get(0).metadata();
        assertEquals("flow-A", metadata.correlationId());
        assertEquals("foo", metadata.tenantId());
    }

    @Test
    void events_that_disagree_leave_the_message_to_the_tenant_alone() {
        publishFromSliceWith(eventWith("flow-A"), eventWith("flow-B"));
        assertTenantAlone();
    }

    @Test
    void a_null_beside_a_value_is_not_agreement() {
        publishFromSliceWith(eventWith("flow-A"), eventWith(null));
        assertTenantAlone();
    }

    @Test
    void a_value_beside_a_null_is_not_agreement_either() {
        publishFromSliceWith(eventWith(null), eventWith("flow-A"));
        assertTenantAlone();
    }

    @Test
    void a_slice_with_no_events_leaves_the_message_to_the_tenant_alone() {
        publishFromSliceWith();
        assertTenantAlone();
    }

    @Test
    void events_with_no_metadata_at_all_leave_the_message_to_the_tenant_alone() {
        publishFromSliceWith(eventWith(null), eventWith(null));
        assertTenantAlone();
    }

    @Test
    void causation_is_left_out_even_when_every_event_agrees_on_it() {
        var agreed = eventWith("flow-A", "message-1", "foo");
        publishFromSliceWith(agreed, eventWith("flow-A", "message-1", "foo"));

        assertEquals(1, theBatch.publishedWithMetadata.size());
        assertNull(theBatch.publishedWithMetadata.get(0).metadata().causationId());
        assertNull(MessageMetadata.from(agreed).causationId());

        // agreeing on causation alone is not agreement on a flow
        publishFromSliceWith(eventWith(null, "message-1", "foo"), eventWith(null, "message-1", "foo"));

        assertEquals(1, theBatch.publishedWithMetadata.size());
        assertEquals(1, theBatch.publishedWithTenantOnly.size());
        assertEquals("foo", theBatch.publishedWithTenantOnly.get(0).tenantId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"reference", "updated", "deleted"})
    void a_stand_in_among_events_that_agree_does_not_cost_the_correlation(String standIn) {
        publishFromSliceWith(eventWith("flow-A"), standInEvent(standIn), eventWith("flow-A"));

        assertTrue(theBatch.publishedWithTenantOnly.isEmpty());
        assertEquals(1, theBatch.publishedWithMetadata.size());
        assertEquals("flow-A", theBatch.publishedWithMetadata.get(0).metadata().correlationId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"reference", "updated", "deleted"})
    void a_slice_holding_only_stand_ins_leaves_the_message_to_the_tenant_alone(String standIn) {
        publishFromSliceWith(standInEvent(standIn), standInEvent(standIn));
        assertTenantAlone();
    }

    @Test
    void a_null_on_an_appended_event_still_means_no_agreement_beside_a_stand_in() {
        publishFromSliceWith(eventWith("flow-A"), standInEvent("reference"), eventWith(null));
        assertTenantAlone();
    }

    @Test
    void every_plain_message_on_the_slice_carries_the_events_metadata() {
        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "foo", List.of(eventWith("flow-A")));
        slice.publishMessage(new ShipOrder("first"));
        slice.publishMessage(new ShipOrder("second"));

        slice.publishMessages(theBatch);

        assertEquals(List.of(new ShipOrder("first"), new ShipOrder("second")),
                theBatch.publishedWithMetadata.stream().map(RecordingSink.WithMetadata::message).toList());
        assertTrue(theBatch.publishedWithMetadata.stream().allMatch(x -> x.metadata().correlationId().equals("flow-A")));
    }

    // ---- through an inline projection

    private static FakeOperations operationsWith(RecordingSink sink) {
        return new FakeOperations().with(MyAggregate.class, new FakeStorage<MyAggregate, UUID>()).withSideEffects(sink);
    }

    private static Event<?> eventForSlice(UUID sliceId, String correlationId) {
        return Event.of(new SliceEvent(sliceId)).streamId(UUID.randomUUID()).tenantId("foo").correlationId(correlationId);
    }

    private static StreamAction startedIn(String tenantId, Event<?>... events) {
        return StreamAction.start(UUID.randomUUID(), events).tenantId(tenantId);
    }

    /** Every event of a stream is in the stream's slice, as a single-stream projection has it. */
    static class ShippingByStreamProjection extends MultiStreamProjection<MyAggregate, UUID> {
        ShippingByStreamProjection() {
            customGrouping((session, events, grouping) -> {
                for (var e : events) grouping.addEvent(e.streamId(), e);
            });
        }

        @Override
        public MyAggregate evolve(MyAggregate snapshot, UUID id, EventEnvelope<?> e) {
            return snapshot != null ? snapshot : new MyAggregate();
        }

        @Override
        public void raiseSideEffects(StorageOperations operations, AggregateEventSlice<MyAggregate> slice) {
            slice.publishMessage(new ShipOrder("plain"));
        }
    }

    static final class MixedByStreamProjection extends ShippingByStreamProjection {
        @Override
        public void raiseSideEffects(StorageOperations operations, AggregateEventSlice<MyAggregate> slice) {
            slice.publishMessage(new ShipOrder("explicit"), new MessageMetadata("foo").correlationId("chosen"));
            super.raiseSideEffects(operations, slice);
        }
    }

    static final class QuietByStreamProjection extends ShippingByStreamProjection {
        @Override
        public void raiseSideEffects(StorageOperations operations, AggregateEventSlice<MyAggregate> slice) {
        }
    }

    static final class ShippingMultiStreamProjection extends MultiStreamProjection<MyAggregate, UUID> {
        ShippingMultiStreamProjection() {
            identity(SliceEvent.class, SliceEvent::sliceId);
        }

        @Override
        public MyAggregate evolve(MyAggregate snapshot, UUID id, EventEnvelope<?> e) {
            return snapshot != null ? snapshot : new MyAggregate();
        }

        @Override
        public void raiseSideEffects(StorageOperations operations, AggregateEventSlice<MyAggregate> slice) {
            slice.publishMessage(new ShipOrder("plain"));
        }
    }

    static final class FanningOutProjection extends MultiStreamProjection<MyAggregate, UUID> {
        record Seen(String correlationId, String causationId) {}

        final List<Seen> metadataSeen = new ArrayList<>();

        FanningOutProjection(FanoutMode mode) {
            if (mode == FanoutMode.BEFORE_GROUPING) {
                identity(ChildEvent.class, ChildEvent::sliceId);
            } else {
                identity(SliceEvent.class, SliceEvent::sliceId);
            }

            fanOut(SliceEvent.class, x -> List.of(new ChildEvent(x.sliceId())), mode);
        }

        @Override
        public MyAggregate evolve(MyAggregate snapshot, UUID id, EventEnvelope<?> e) {
            return snapshot != null ? snapshot : new MyAggregate();
        }

        @Override
        public MyAggregate applyMetadata(MyAggregate snapshot, EventEnvelope<?> lastEvent) {
            metadataSeen.add(new Seen(lastEvent.correlationId(), lastEvent.causationId()));
            return snapshot;
        }

        @Override
        public void raiseSideEffects(StorageOperations operations, AggregateEventSlice<MyAggregate> slice) {
            slice.publishMessage(new ShipOrder("plain"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"reference", "updated", "deleted"})
    void inline_keeps_the_correlation_beside_a_stand_in(String standIn) {
        var sink = new RecordingSink();
        var streamId = UUID.randomUUID();
        var stream = StreamAction.start(streamId,
                eventWith("flow-A").streamId(streamId), standInEvent(standIn).streamId(streamId), eventWith("flow-A").streamId(streamId))
                .tenantId("foo");

        new ShippingByStreamProjection().apply(operationsWith(sink), List.of(stream));

        assertTrue(sink.publishedWithTenantOnly.isEmpty());
        assertEquals(1, sink.publishedWithMetadata.size());
        assertEquals("flow-A", sink.publishedWithMetadata.get(0).metadata().correlationId());
    }

    @Test
    void inline_multi_stream_publishes_with_the_metadata_of_each_slices_events() {
        var sink = new RecordingSink();
        var flowA = startedIn("foo", eventForSlice(UUID.randomUUID(), "flow-A"));
        var flowB = startedIn("foo", eventForSlice(UUID.randomUUID(), "flow-B"));

        new ShippingMultiStreamProjection().apply(operationsWith(sink), List.of(flowA, flowB));

        assertTrue(sink.publishedWithTenantOnly.isEmpty());
        assertEquals(List.of("flow-A", "flow-B"),
                sink.publishedWithMetadata.stream().map(x -> x.metadata().correlationId()).sorted().toList());
    }

    @Test
    void inline_with_no_event_metadata_publishes_with_the_tenant_alone() {
        var sink = new RecordingSink();
        var streamId = UUID.randomUUID();
        var stream = StreamAction.start(streamId, eventWith(null).streamId(streamId)).tenantId("foo");

        new ShippingByStreamProjection().apply(operationsWith(sink), List.of(stream));

        assertTrue(sink.publishedWithMetadata.isEmpty());
        assertEquals(1, sink.publishedWithTenantOnly.size());
        assertEquals("foo", sink.publishedWithTenantOnly.get(0).tenantId());
    }

    @Test
    void an_inline_projection_that_publishes_nothing_never_starts_a_sink() {
        // no sink: asking for one throws
        var operations = new FakeOperations().with(MyAggregate.class, new FakeStorage<MyAggregate, UUID>());
        operations.enableSideEffectsOnInlineProjections = true;

        var streamId = UUID.randomUUID();
        var stream = StreamAction.start(streamId, eventWith("flow-A").streamId(streamId)).tenantId("foo");

        new QuietByStreamProjection().apply(operations, List.of(stream));
    }

    @Test
    void explicit_metadata_wins_over_what_the_events_agree_on() {
        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "foo", List.of(eventWith("flow-A")));
        var explicitMetadata = new MessageMetadata("bar").correlationId("chosen").causationId("chosen-cause");

        slice.publishMessage(new ShipOrder("explicit"), explicitMetadata);

        assertEquals(1, slice.publishedMessagesWithMetadata().size());
        assertEquals("chosen", slice.publishedMessagesWithMetadata().get(0).getValue().correlationId());

        // the slice hands on only the messages that came without metadata
        slice.publishMessages(theBatch);
        assertTrue(theBatch.publishedWithMetadata.isEmpty());
        assertTrue(theBatch.publishedWithTenantOnly.isEmpty());
    }

    @Test
    void explicit_metadata_wins_through_an_inline_projection() {
        var sink = new RecordingSink();
        var streamId = UUID.randomUUID();
        var stream = StreamAction.start(streamId, eventWith("flow-A").streamId(streamId)).tenantId("foo");

        new MixedByStreamProjection().apply(operationsWith(sink), List.of(stream));

        assertEquals(List.of(new ShipOrder("plain"), new ShipOrder("explicit")),
                sink.publishedWithMetadata.stream().map(RecordingSink.WithMetadata::message).toList());
        assertEquals(List.of("flow-A", "chosen"),
                sink.publishedWithMetadata.stream().map(x -> x.metadata().correlationId()).toList());
    }

    @Test
    void metadata_from_an_event_copies_its_correlation_and_tenant() {
        var metadata = MessageMetadata.from(eventWith("flow-A", null, "bar"));

        assertEquals("flow-A", metadata.correlationId());
        assertEquals("bar", metadata.tenantId());
    }

    @Test
    void metadata_from_an_event_with_no_metadata_says_nothing() {
        var metadata = MessageMetadata.from(eventWith(null, null, "bar"));

        assertFalse(metadata.correlationIdEnabled());
        assertFalse(metadata.causationIdEnabled());
        assertEquals("bar", metadata.tenantId());
    }

    @Test
    void a_projection_can_attribute_each_message_to_its_own_event_in_a_mixed_slice() {
        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "foo", List.of(eventWith("flow-A"), eventWith("flow-B")));

        for (var e : slice.events()) {
            slice.publishMessage(new ShipOrder("each"), MessageMetadata.from(e));
        }

        assertEquals(List.of("flow-A", "flow-B"),
                slice.publishedMessagesWithMetadata().stream().map(x -> x.getValue().correlationId()).toList());
    }

    @Test
    void fanning_out_keeps_the_correlation_the_events_agree_on() {
        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "foo", List.of(eventWith("flow-A"), eventWith("flow-A")));
        slice.fanOut(AEvent.class, x -> List.of(new BEvent(), new BEvent()));

        publishFrom(slice);

        assertTrue(theBatch.publishedWithTenantOnly.isEmpty());
        assertEquals(1, theBatch.publishedWithMetadata.size());
        assertEquals("flow-A", theBatch.publishedWithMetadata.get(0).metadata().correlationId());
    }

    @Test
    void replacing_events_keeps_the_correlation_the_events_agree_on() {
        var replaced = eventWith("flow-A");
        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "foo", List.of(replaced, eventWith("flow-A")));
        slice.replaceEvent(replaced, new BEvent());
        slice.replaceEvent(1, new BEvent());

        publishFrom(slice);

        assertTrue(theBatch.publishedWithTenantOnly.isEmpty());
        assertEquals(1, theBatch.publishedWithMetadata.size());
        assertEquals("flow-A", theBatch.publishedWithMetadata.get(0).metadata().correlationId());
    }

    @Test
    void a_slice_of_events_built_with_with_data_keeps_their_correlation() {
        var source = eventWith("flow-A");
        publishFromSliceWith(source.withData(new BEvent()), source.withData(new BEvent()));

        assertTrue(theBatch.publishedWithTenantOnly.isEmpty());
        assertEquals(1, theBatch.publishedWithMetadata.size());
        assertEquals("flow-A", theBatch.publishedWithMetadata.get(0).metadata().correlationId());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "flow-B")
    void fanning_out_does_not_make_events_agree_that_did_not(String other) {
        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "foo", List.of(eventWith("flow-A"), eventWith(other)));
        slice.fanOut(AEvent.class, x -> List.of(new BEvent()));

        publishFrom(slice);
        assertTenantAlone();
    }

    @Test
    void causation_on_a_fanned_out_event_stays_off_the_message() {
        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "foo", List.of(eventWith("flow-A", "message-1", "foo")));
        slice.fanOut(AEvent.class, x -> List.of(new BEvent()));

        publishFrom(slice);

        assertEquals(1, theBatch.publishedWithMetadata.size());
        var metadata = theBatch.publishedWithMetadata.get(0).metadata();
        assertEquals("flow-A", metadata.correlationId());
        assertNull(metadata.causationId());
    }

    @Test
    void a_projection_can_attribute_a_fanned_out_message_to_its_sources_flow() {
        var slice = new EventSlice<User, UUID>(UUID.randomUUID(), "foo", List.of(eventWith("flow-A"), eventWith("flow-B")));
        slice.fanOut(AEvent.class, x -> List.of(new BEvent()));

        assertEquals(List.of("flow-A", "flow-A", "flow-B", "flow-B"),
                slice.events().stream().map(x -> MessageMetadata.from(x).correlationId()).toList());
    }

    @ParameterizedTest
    @EnumSource(FanoutMode.class)
    void inline_fan_out_publishes_with_the_correlation_of_the_source_event(FanoutMode mode) {
        var sink = new RecordingSink();
        var flowA = startedIn("foo", eventForSlice(UUID.randomUUID(), "flow-A"));
        var flowB = startedIn("foo", eventForSlice(UUID.randomUUID(), "flow-B"));

        new FanningOutProjection(mode).apply(operationsWith(sink), List.of(flowA, flowB));

        assertTrue(sink.publishedWithTenantOnly.isEmpty());
        assertEquals(List.of("flow-A", "flow-B"),
                sink.publishedWithMetadata.stream().map(x -> x.metadata().correlationId()).sorted().toList());
    }

    @Test
    void apply_metadata_sees_the_correlation_and_causation_of_a_fanned_out_event() {
        var source = eventForSlice(UUID.randomUUID(), "flow-A").causationId("message-1");
        var projection = new FanningOutProjection(FanoutMode.AFTER_GROUPING);

        projection.apply(operationsWith(new RecordingSink()), List.of(startedIn("foo", source)));

        assertEquals(List.of(new FanningOutProjection.Seen("flow-A", "message-1"), new FanningOutProjection.Seen("flow-A", "message-1")),
                projection.metadataSeen);
    }

    /** JVM only: an inline projection cannot append the events its side effects raise. */
    @Test
    void an_inline_projection_cannot_raise_events() {
        class Raising extends ShippingByStreamProjection {
            @Override
            public void raiseSideEffects(StorageOperations operations, AggregateEventSlice<MyAggregate> slice) {
                slice.appendEvent(new BEvent());
            }
        }

        var streamId = UUID.randomUUID();
        var stream = StreamAction.start(streamId, eventWith("flow-A").streamId(streamId)).tenantId("foo");

        var refused = assertThrows(IllegalStateException.class,
                () -> new Raising().apply(operationsWith(new RecordingSink()), List.of(stream)));
        assertEquals("Events cannot be appended in projection side effects from Inline projections", refused.getMessage());
    }

    private static final class RecordingBatch implements ProjectionBatch {
        final List<RecordingSink.WithTenant> publishedWithTenantOnly = new ArrayList<>();
        final List<RecordingSink.WithMetadata> publishedWithMetadata = new ArrayList<>();

        @Override public void publishMessage(Object message, String tenantId) { publishedWithTenantOnly.add(new RecordingSink.WithTenant(message, tenantId)); }
        @Override public void publishMessage(Object message, MessageMetadata metadata) { publishedWithMetadata.add(new RecordingSink.WithMetadata(message, metadata)); }
        @Override public void quickAppendEventWithVersion(StreamAction action, Event<?> event) { throw new UnsupportedOperationException(); }
        @Override public void updateStreamVersion(StreamAction action) { throw new UnsupportedOperationException(); }
        @Override public void quickAppendEvents(StreamAction action) { throw new UnsupportedOperationException(); }
        @Override public void execute() { }
        @Override public void recordProgress(EventRange range) { }
        @Override public StorageOperations sessionForTenant(String tenantId) { throw new UnsupportedOperationException(); }
        @Override public void close() { }
    }
}
