package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.daemon.ActionType;
import net.jasperfx.events.grouping.TenancyGrouping;
import org.junit.jupiter.api.Test;

/**
 * JVM only: what a multi-stream projection gives a store that works on one identity: where the identity's events
 * are read from, the slice of the identity out of events read for it, and the document built again from them.
 * JasperFx tests these through Marten's parked-identity replays.
 */
class OneIdentityTests {
    record OrderNumber(UUID value) {}
    record OrderPlaced(UUID orderId) {}
    record OrderShipped(UUID orderId) {}
    record OrderClosed(UUID orderId) {}

    static final class OrderSummary {
        UUID id;
        final List<String> applied = new ArrayList<>();
    }

    abstract static class Summaries extends MultiStreamProjection<OrderSummary, UUID> {
        @Override
        public OrderSummary evolve(OrderSummary snapshot, UUID id, EventEnvelope<?> event) {
            if (event.data() instanceof OrderClosed) return null;
            var doc = snapshot != null ? snapshot : new OrderSummary();
            doc.applied.add(event.data().getClass().getSimpleName() + "@" + event.sequence());
            return doc;
        }
    }

    static final class ByFunction extends Summaries {
        ByFunction() {
            identity(OrderPlaced.class, OrderPlaced::orderId);
            identity(OrderShipped.class, OrderShipped::orderId);
            identity(OrderClosed.class, OrderClosed::orderId);
        }
    }

    static final class ByStreamAndTag extends Summaries {
        ByStreamAndTag() {
            identityFromStream(OrderPlaced.class);
            identityFromTag(OrderNumber.class);
        }
    }

    static final class ByCustomGrouping extends Summaries {
        ByCustomGrouping() {
            customGrouping((session, events, grouping) -> { });
        }
    }

    private static FakeStorage<OrderSummary, UUID> storage() {
        return new FakeStorage<>(doc -> doc.id, (doc, id) -> doc.id = id);
    }

    @Test
    void declared_rules_read_an_identity_from_its_stream_and_its_tags() {
        var plan = new ByStreamAndTag().identitySources();

        assertEquals(IdentityAccessClass.TAG, plan.access().accessClass());
        assertEquals(List.of(IdentityEventSource.STREAM, IdentityEventSource.TAG), plan.sources());
        assertEquals(List.of(OrderNumber.class), new ByStreamAndTag().identityTagTypes());
    }

    @Test
    void function_rules_can_only_scan_until_the_slice_index_is_on() {
        var projection = new ByFunction();
        assertEquals(List.of(IdentityEventSource.SCAN), projection.identitySources().sources());

        projection.options().useSliceIndex();
        assertEquals(List.of(IdentityEventSource.SLICE_INDEX), projection.identitySources().sources());
    }

    @Test
    void a_custom_grouping_replays_from_the_slice_index_as_recorded_or_by_grouping_again() {
        var projection = new ByCustomGrouping();
        projection.options().useSliceIndex();
        assertTrue(projection.identityAccess().reason().contains("without running the custom grouping again"),
                projection.identityAccess().reason());

        projection.options().useSliceIndex().rerunCustomGroupingOnReplay();
        assertTrue(projection.identityAccess().reason().contains("rerunCustomGroupingOnReplay()"),
                projection.identityAccess().reason());
    }

    @Test
    void grouping_across_tenants_says_how_to_make_it_findable() {
        var projection = new ByStreamAndTag();
        projection.tenancyGrouping(TenancyGrouping.ACROSS_TENANTS);

        assertEquals(IdentityAccessClass.SCAN_ONLY, projection.identityAccess().accessClass());
        assertTrue(projection.identityAccess().reason().endsWith("Turn on the slice index with useSliceIndex()."));
    }

    @Test
    void the_slice_of_an_identity_is_what_the_rules_give_it_out_of_the_events_read() {
        var mine = UUID.randomUUID();
        var other = UUID.randomUUID();
        var candidates = new ArrayList<EventEnvelope<?>>(List.of(
                Event.of(new OrderPlaced(mine)).tenantId("red").sequence(1),
                Event.of(new OrderPlaced(other)).tenantId("red").sequence(2),
                Event.of(new OrderShipped(mine)).tenantId("red").sequence(3),
                Event.of(new OrderShipped(mine)).tenantId("blue").sequence(4)));

        var slice = new ByFunction().sliceForIdentity(null, "red", mine, candidates, false);

        assertEquals(mine, slice.id());
        assertEquals("red", slice.tenantId());
        assertEquals(List.of(1L, 3L), slice.events().stream().map(EventEnvelope::sequence).toList());

        assertNull(new ByFunction().sliceForIdentity(null, "red", UUID.randomUUID(), candidates, false));
    }

    @Test
    void the_slice_of_an_identity_as_the_index_recorded_it_is_the_events_as_they_are() {
        var mine = UUID.randomUUID();
        var candidates = new ArrayList<EventEnvelope<?>>(List.of(
                Event.of(new OrderPlaced(UUID.randomUUID())).tenantId("red").sequence(1),
                Event.of(new OrderShipped(UUID.randomUUID())).tenantId("red").sequence(2)));

        var slice = new ByCustomGrouping().sliceForIdentity(null, "red", mine, candidates, true);

        assertEquals(2, slice.count());
    }

    @Test
    void an_identity_is_taken_as_itself_or_read_from_its_stored_text() {
        var projection = new ByFunction();
        var id = UUID.randomUUID();

        assertEquals(id, projection.coerceIdentity(id));
        assertEquals(id, projection.coerceIdentity(id.toString()));

        var refused = assertThrows(IllegalArgumentException.class, () -> projection.coerceIdentity(42));
        assertEquals("Projection 'OrderSummary' is keyed by java.util.UUID, not java.lang.Integer.", refused.getMessage());
    }

    @Test
    void refolding_an_identity_builds_its_document_from_nothing_in_sequence_order() {
        var id = UUID.randomUUID();
        var storage = storage();
        var stale = new OrderSummary();
        stale.applied.add("stale");
        storage.documents.put(id, stale);
        var operations = new FakeOperations().with(OrderSummary.class, storage);

        var action = new ByFunction().refoldIdentity(operations, "red", id, List.of(
                Event.of(new OrderShipped(id)).sequence(9), Event.of(new OrderPlaced(id)).sequence(4)));

        assertEquals(ActionType.STORE, action);
        assertEquals(List.of("hardDeleteById " + id, "store " + id + " in red"), storage.calls);
        var rebuilt = storage.documents.get(id);
        assertNotSame(stale, rebuilt);
        assertEquals(List.of("OrderPlaced@4", "OrderShipped@9"), rebuilt.applied);
        assertEquals(id, rebuilt.id);
    }

    @Test
    void refolding_an_identity_with_no_events_only_removes_its_document() {
        var id = UUID.randomUUID();
        var storage = storage();
        storage.documents.put(id, new OrderSummary());

        var action = new ByFunction().refoldIdentity(new FakeOperations().with(OrderSummary.class, storage), "red", id, List.of());

        assertEquals(ActionType.NOTHING, action);
        assertEquals(List.of("hardDeleteById " + id), storage.calls);
        assertTrue(storage.documents.isEmpty());
    }

    @Test
    void refolding_an_identity_whose_events_end_it_stores_nothing() {
        var id = UUID.randomUUID();
        var storage = storage();

        var action = new ByFunction().refoldIdentity(new FakeOperations().with(OrderSummary.class, storage), "red", id, List.of(
                Event.of(new OrderPlaced(id)).sequence(1), Event.of(new OrderClosed(id)).sequence(2)));

        // nothing was stored before the events, so a document the events ended is nothing to write
        assertEquals(ActionType.NOTHING, action);
        assertEquals(List.of("hardDeleteById " + id), storage.calls);
    }
}
