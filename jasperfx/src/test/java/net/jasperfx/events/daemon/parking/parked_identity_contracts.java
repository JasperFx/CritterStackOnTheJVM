package net.jasperfx.events.daemon.parking;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventDeserializationFailureException;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.daemon.ErrorHandlingOptions;
import net.jasperfx.events.daemon.EventFailureContext;
import net.jasperfx.events.daemon.ParkedIdentityText;
import net.jasperfx.events.daemon.ParkedLimitReachedException;
import net.jasperfx.events.daemon.ProjectionErrorAction;
import net.jasperfx.events.daemon.ShardFailure;
import net.jasperfx.events.daemon.ShardFailureCategory;
import net.jasperfx.events.grouping.RuleBasedEventSlicer;
import net.jasperfx.events.grouping.SliceGroup;
import net.jasperfx.events.grouping.TenancyGrouping;
import net.jasperfx.projections.AsyncOptions;
import net.jasperfx.projections.IdentityAccess;
import net.jasperfx.projections.IdentityAccessClass;
import net.jasperfx.projections.IdentityEventSource;
import net.jasperfx.projections.InvalidProjectionException;
import net.jasperfx.projections.MultiStreamProjection;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.SliceIndexGroupingReplay;
import net.jasperfx.projections.SliceIndexRetention;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * EventTests/Daemon/Parking/parked_identity_contracts.cs (JasperFx v3.38.1).
 *
 * <p>Not here: {@code the_descriptor_carries_the_actions} (the descriptors are the monitoring node's) and
 * {@code a_composite_does_not_park} (in {@code CompositeProjectionTests}, with the composite projections). {@code a_single_stream_projection_can_park}
 * reads the access of a single-stream projection from the model's own constant, since the JVM's
 * {@code SingleStreamProjection} is an interface that carries no daemon state. The reason texts name the JVM's
 * calls where .NET's name its own.
 */
class parked_identity_contracts {
    record OrderNumber(UUID value) {}
    record OrderCode(String value) {}
    record SeatNumber(int value) {}

    record OrderPlaced(UUID orderId) {}
    record OrderShipped(UUID orderId) {}
    record OrderCancelled(UUID orderId) {}

    static final class OrderSummary {
        UUID id;
        int events;
    }

    static final class TenantSummary {
        String id = "";
        int events;
    }

    abstract static class OrderSummaryProjection extends MultiStreamProjection<OrderSummary, UUID> {
        @Override
        public OrderSummary evolve(OrderSummary snapshot, UUID id, EventEnvelope<?> event) {
            var doc = snapshot != null ? snapshot : new OrderSummary();
            doc.events++;
            return doc;
        }
    }

    static final class OrderSummaryByDelegate extends OrderSummaryProjection {
        OrderSummaryByDelegate() {
            identity(OrderPlaced.class, OrderPlaced::orderId);
        }
    }

    static final class OrderSummaryByTwoDelegates extends OrderSummaryProjection {
        OrderSummaryByTwoDelegates() {
            identity(OrderPlaced.class, OrderPlaced::orderId);
            identity(OrderShipped.class, OrderShipped::orderId);
        }
    }

    static final class OrderSummaryByManyDelegates extends OrderSummaryProjection {
        OrderSummaryByManyDelegates() {
            identity(OrderPlaced.class, OrderPlaced::orderId);
            identity(OrderShipped.class, OrderShipped::orderId);
            identities(OrderCancelled.class, x -> List.of(x.orderId()));
        }
    }

    static final class OrderSummaryByStream extends OrderSummaryProjection {
        OrderSummaryByStream() {
            identityFromStream(OrderPlaced.class);
            identityFromStream(OrderShipped.class);
        }
    }

    static final class OrderSummaryByTag extends OrderSummaryProjection {
        OrderSummaryByTag() {
            identityFromTag(OrderNumber.class);
            identityFromStream(OrderShipped.class);
        }
    }

    static final class OrderSummaryMixed extends OrderSummaryProjection {
        OrderSummaryMixed() {
            identityFromTag(OrderNumber.class);
            identity(OrderShipped.class, OrderShipped::orderId);
        }
    }

    static final class OrderSummaryByCustomGrouping extends OrderSummaryProjection {
        OrderSummaryByCustomGrouping() {
            customGrouping((session, events, grouping) -> { });
        }
    }

    static final class TenantRollupSummary extends MultiStreamProjection<TenantSummary, String> {
        TenantRollupSummary() {
            rollUpByTenant();
        }

        @Override
        public TenantSummary evolve(TenantSummary snapshot, String id, EventEnvelope<?> event) {
            var doc = snapshot != null ? snapshot : new TenantSummary();
            doc.events++;
            return doc;
        }
    }

    @Test
    void the_defaults_do_not_park() {
        var options = new ErrorHandlingOptions();

        assertEquals(ProjectionErrorAction.PAUSE, options.applyErrors());
        assertEquals(ProjectionErrorAction.PAUSE, options.serializationErrors());
        assertEquals(1000, options.maxParkedIdentitiesPerShard());
        assertEquals(20, options.parkedTripMinimum());
        assertEquals(0.5, options.parkedTripFraction());
        assertEquals(10, options.parkedReplayBatchSize());
    }

    @Test
    void the_skip_flags_map_onto_the_actions_both_ways() {
        var options = new ErrorHandlingOptions().skipApplyErrors(true).skipSerializationErrors(true);

        assertEquals(ProjectionErrorAction.SKIP, options.applyErrors());
        assertEquals(ProjectionErrorAction.SKIP, options.serializationErrors());

        options.skipApplyErrors(false);
        assertEquals(ProjectionErrorAction.PAUSE, options.applyErrors());

        options.applyErrors(ProjectionErrorAction.PARK);
        assertFalse(options.skipApplyErrors());

        options.serializationErrors(ProjectionErrorAction.SKIP);
        assertTrue(options.skipSerializationErrors());
    }

    static Stream<Arguments> identities() {
        var guid = UUID.fromString("8b1d3e0c-5a5b-4c1e-9a0e-2a3b4c5d6e7f");
        return Stream.of(
                Arguments.of(guid, "8b1d3e0c-5a5b-4c1e-9a0e-2a3b4c5d6e7f", "guid"),
                Arguments.of("order/12", "order/12", "string"),
                Arguments.of(1234567, "1234567", "int"),
                Arguments.of(9876543210L, "9876543210", "long"),
                Arguments.of(new OrderNumber(guid), "8b1d3e0c-5a5b-4c1e-9a0e-2a3b4c5d6e7f", "guid"),
                Arguments.of(new OrderCode("ABC"), "ABC", "string"),
                Arguments.of(new SeatNumber(-42), "-42", "int"));
    }

    @ParameterizedTest
    @MethodSource("identities")
    void identity_text_round_trips(Object identity, String text, String type) {
        assertEquals(text, ParkedIdentityText.format(identity));
        assertEquals(type, ParkedIdentityText.typeNameOf(identity));
        assertEquals(identity, ParkedIdentityText.parse(text, identity.getClass()));
    }

    @Test
    void identity_text_ignores_the_current_culture() {
        var original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("sv-SE"));

            assertEquals("-1234567", ParkedIdentityText.format(-1234567L));
            assertEquals(-1234567L, ParkedIdentityText.parse("-1234567", Long.class));
        } finally {
            Locale.setDefault(original);
        }
    }

    @Test
    void a_parked_limit_is_its_own_failure_category() {
        var shard = ShardName.compose("Trip");
        var failure = ShardFailure.of(new ParkedLimitReachedException(shard, "too many", null), Instant.now());

        assertEquals(ShardFailureCategory.PARKED_LIMIT_REACHED, failure.category());
    }

    @Test
    void a_deserialization_failure_can_name_its_stream_and_tenant() {
        var stream = UUID.randomUUID();
        EventFailureContext context = new EventDeserializationFailureException(12, "trip_started", new Exception())
                .stream(stream, null, "red");

        assertEquals(stream, context.streamId());
        assertEquals("red", context.tenantId());
        assertNull(context.streamKey());
    }

    @Test
    void a_single_stream_projection_can_park() {
        var access = IdentityAccess.singleStream();

        assertEquals(IdentityAccessClass.SINGLE_STREAM, access.accessClass());
        assertTrue(access.exact());
        assertTrue(access.canPark());
    }

    @Test
    void a_delegate_makes_a_multi_stream_projection_scan_only() {
        var access = new OrderSummaryByDelegate().identityAccess();

        assertEquals(IdentityAccessClass.SCAN_ONLY, access.accessClass());
        assertFalse(access.exact());
        assertFalse(access.canPark());
        assertTrue(access.reason().contains("identity(parked_identity_contracts.OrderPlaced.class, ...)"), access.reason());
        assertTrue(access.reason().contains("identityFromTag"), access.reason());
    }

    private static final String CANT_BE_INVERTED =
            " can't be inverted to find one identity's events. Declare the grouping with identityFromStream(eventType) or"
                    + " identityFromTag(tagType) instead, or turn on the slice index with useSliceIndex().";

    private static final String PLACED = "parked_identity_contracts.OrderPlaced.class";
    private static final String SHIPPED = "parked_identity_contracts.OrderShipped.class";
    private static final String CANCELLED = "parked_identity_contracts.OrderCancelled.class";

    @Test
    void the_reason_for_one_delegate() {
        assertEquals("identity(" + PLACED + ", ...) is a function, which" + CANT_BE_INVERTED,
                new OrderSummaryByDelegate().identityAccess().reason());
    }

    @Test
    void the_reason_for_two_delegates() {
        assertEquals("identity(" + PLACED + ", ...) and identity(" + SHIPPED + ", ...) are functions, which" + CANT_BE_INVERTED,
                new OrderSummaryByTwoDelegates().identityAccess().reason());
    }

    @Test
    void the_reason_for_many_delegates() {
        assertEquals("identity(" + PLACED + ", ...), identity(" + SHIPPED + ", ...) and identities(" + CANCELLED
                        + ", ...) are functions, which" + CANT_BE_INVERTED,
                new OrderSummaryByManyDelegates().identityAccess().reason());
    }

    @Test
    void declared_stream_rules_are_exact() {
        var access = new OrderSummaryByStream().identityAccess();

        assertEquals(IdentityAccessClass.STREAM, access.accessClass());
        assertTrue(access.exact());
        assertTrue(access.canPark());
        assertEquals(IdentityEventSource.STREAM, access.source());
    }

    @Test
    void declared_tag_rules_are_exact_and_ask_for_the_tags() {
        var projection = new OrderSummaryByTag();

        assertEquals(IdentityAccessClass.TAG, projection.identityAccess().accessClass());
        assertTrue(projection.identityAccess().exact());
        assertTrue(projection.includeEventTags());
    }

    @Test
    void the_slice_index_makes_a_delegate_grouping_findable() {
        var projection = new OrderSummaryByDelegate();
        assertEquals(IdentityAccessClass.SCAN_ONLY, projection.identityAccess().accessClass());
        assertTrue(projection.identityAccess().reason().contains("useSliceIndex()"));

        projection.options().useSliceIndex();

        assertEquals(IdentityAccessClass.SLICE_INDEX, projection.identityAccess().accessClass());
        assertTrue(projection.identityAccess().canPark());
        assertEquals(IdentityEventSource.SLICE_INDEX, projection.identityAccess().source());
        assertTrue(projection.identityAccess().reason().contains("ForParking"), projection.identityAccess().reason());
    }

    @Test
    void the_slice_index_keeps_seven_days_for_parking_by_default() {
        var options = new AsyncOptions().useSliceIndex();

        assertEquals(SliceIndexRetention.forParking(Duration.ofDays(7)), options.retention());
        assertFalse(options.retention().isFull());
        assertEquals(SliceIndexGroupingReplay.AS_RECORDED, options.customGroupingReplay());
        assertEquals(Duration.ofHours(1), options.pruneInterval());

        assertTrue(options.keepEverything().retention().isFull());
        assertEquals(SliceIndexGroupingReplay.RERUN_GROUPING, options.rerunCustomGroupingOnReplay().customGroupingReplay());
        assertSame(SliceIndexRetention.full(), new AsyncOptions().useSliceIndex(SliceIndexRetention.full()).retention());

        assertThrows(IllegalArgumentException.class, () -> SliceIndexRetention.forParking(Duration.ZERO));
    }

    @Test
    void using_the_slice_index_twice_keeps_one_set_of_options() {
        var options = new AsyncOptions();

        assertSame(options.useSliceIndex(), options.useSliceIndex());
        assertNotNull(options.sliceIndex());
    }

    @Test
    void grouping_across_tenants_needs_the_slice_index() {
        var projection = new OrderSummaryByStream();
        projection.tenancyGrouping(TenancyGrouping.ACROSS_TENANTS);
        assertEquals(IdentityAccessClass.SCAN_ONLY, projection.identityAccess().accessClass());

        projection.options().useSliceIndex();
        assertEquals(IdentityAccessClass.SLICE_INDEX, projection.identityAccess().accessClass());
    }

    @Test
    void rolling_up_by_tenant_stays_scan_only_with_the_slice_index() {
        var projection = new TenantRollupSummary();
        projection.options().useSliceIndex();

        assertEquals(IdentityAccessClass.SCAN_ONLY, projection.identityAccess().accessClass());
    }

    @Test
    void one_delegate_among_declared_rules_is_scan_only() {
        var access = new OrderSummaryMixed().identityAccess();

        assertEquals(IdentityAccessClass.SCAN_ONLY, access.accessClass());
        assertTrue(access.reason().contains("identity(" + SHIPPED), access.reason());
    }

    @Test
    void custom_grouping_is_scan_only() {
        assertEquals(IdentityAccessClass.SCAN_ONLY, new OrderSummaryByCustomGrouping().identityAccess().accessClass());
    }

    @Test
    void identity_from_stream_groups_by_the_events_stream() {
        var slicer = new RuleBasedEventSlicer<OrderSummary, UUID>(UUID.class).identityFromStream(OrderPlaced.class);

        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var events = new ArrayList<EventEnvelope<?>>(List.of(
                Event.of(new OrderPlaced(UUID.randomUUID())).streamId(first),
                Event.of(new OrderPlaced(UUID.randomUUID())).streamId(second),
                Event.of(new OrderShipped(UUID.randomUUID())).streamId(first)));

        var group = new SliceGroup<OrderSummary, UUID>();
        slicer.slice(null, events, group);

        assertEquals(1, group.findSlice(first).count());
        assertEquals(1, group.findSlice(second).count());
    }

    @Test
    void identity_from_tag_groups_by_every_tag_value_of_the_type() {
        var slicer = new RuleBasedEventSlicer<OrderSummary, UUID>(UUID.class).identityFromTag(OrderNumber.class);

        var one = UUID.randomUUID();
        var two = UUID.randomUUID();

        var both = Event.of(new OrderPlaced(one))
                .withTag(new OrderNumber(one)).withTag(new OrderNumber(two)).withTag(new OrderCode("ignored"));
        var single = Event.of(new OrderShipped(one)).withTag(new OrderNumber(one));
        var untagged = Event.of(new OrderShipped(two));

        var group = new SliceGroup<OrderSummary, UUID>();
        slicer.slice(null, new ArrayList<>(List.of(both, single, untagged)), group);

        assertEquals(2, group.findSlice(one).count());
        assertEquals(1, group.findSlice(two).count());
        assertSame(both, group.findSlice(two).events().get(0));
        assertEquals(2, group.slices().size());
    }

    @Test
    void identity_from_tag_refuses_an_identity_the_tag_does_not_wrap() {
        assertThrows(InvalidProjectionException.class,
                () -> new RuleBasedEventSlicer<OrderSummary, UUID>(UUID.class).identityFromTag(OrderCode.class));
    }
}
