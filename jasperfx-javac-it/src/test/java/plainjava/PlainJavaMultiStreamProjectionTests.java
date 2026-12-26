package plainjava;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.jasperfx.events.AggregateEventSlice;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventSlice;
import net.jasperfx.events.MessageMetadata;
import net.jasperfx.events.MessageSink;
import net.jasperfx.events.References;
import net.jasperfx.events.StorageConstants;
import net.jasperfx.events.StorageOperations;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.daemon.AggregationScope;
import net.jasperfx.events.daemon.ProjectionStorage;
import net.jasperfx.events.grouping.FanoutMode;
import net.jasperfx.events.grouping.SliceGroup;
import net.jasperfx.events.grouping.TenancyGrouping;
import net.jasperfx.projections.EventRange;
import net.jasperfx.projections.IdentityAccessClass;
import net.jasperfx.projections.InvalidProjectionException;
import net.jasperfx.projections.MultiStreamProjection;
import net.jasperfx.projections.ProjectionSession;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.SnapshotAction;
import org.junit.jupiter.api.Test;

/**
 * Issue #29: a multi-stream projection written in plain Java, compiled by javac alone: the grouping rules, a
 * fan-out, a delete event, enrichment, side effects, the inline pass and a projection that decides its own
 * action. No annotation processor and no Kotlin.
 */
class PlainJavaMultiStreamProjectionTests {
    public record CustomerId(UUID value) {}

    public record Customer(String id, String name) {}

    public record OrderPlaced(CustomerId customer, double amount) {}

    public record OrderRefunded(CustomerId customer, double amount) {}

    public record Shipment(List<Parcel> parcels) {}

    public record Parcel(CustomerId customer, int weight) {}

    public record CustomerClosed(CustomerId customer) {}

    public record CustomerNamed(CustomerId customer, String customerKey) {}

    public record TotalChanged(CustomerId customer, double total) {}

    public static final class CustomerTotals {
        public CustomerId id;
        public String name;
        public double total;
        public int weight;
    }

    /** One document per customer, from the events of every order and shipment stream. */
    public static final class CustomerTotalsProjection extends MultiStreamProjection<CustomerTotals, CustomerId> {
        public CustomerTotalsProjection() {
            identity(OrderPlaced.class, OrderPlaced::customer);
            identity(OrderRefunded.class, OrderRefunded::customer);
            identity(CustomerNamed.class, CustomerNamed::customer);
            identity(CustomerClosed.class, CustomerClosed::customer);
            identity(Parcel.class, Parcel::customer);
            fanOut(Shipment.class, Shipment::parcels, FanoutMode.BEFORE_GROUPING);
            deleteEvent(CustomerClosed.class);
        }

        @Override
        public CustomerTotals evolve(CustomerTotals snapshot, CustomerId id, EventEnvelope<?> event) {
            var totals = snapshot != null ? snapshot : new CustomerTotals();
            switch (event.data()) {
                case OrderPlaced placed -> totals.total += placed.amount();
                case OrderRefunded refunded -> totals.total -= refunded.amount();
                case Parcel parcel -> totals.weight += parcel.weight();
                case References<?> reference when reference.entity() instanceof Customer customer -> totals.name = customer.name();
                default -> { }
            }
            return totals;
        }

        @Override
        public void enrichEvents(SliceGroup<CustomerTotals, CustomerId> group, ProjectionSession session) {
            group.enrichWith(Customer.class)
                    .forEvent(CustomerNamed.class)
                    .forEntityId(CustomerNamed::customerKey)
                    .addReferences();
        }

        @Override
        public void raiseSideEffects(StorageOperations operations, AggregateEventSlice<CustomerTotals> slice) {
            // a slice that was deleted still carries its last snapshot, as in JasperFx, so look at the events
            var closed = slice.events().stream().anyMatch(e -> e.data() instanceof CustomerClosed);
            if (!closed) slice.publishMessage(new TotalChanged(slice.snapshot().id, slice.snapshot().total));
        }
    }

    /** A projection that decides the action itself, where .NET overrides {@code DetermineAction}. */
    public static final class LastOrderProjection extends MultiStreamProjection<CustomerTotals, CustomerId> {
        public LastOrderProjection() {
            identity(OrderPlaced.class, OrderPlaced::customer);
            identity(OrderRefunded.class, OrderRefunded::customer);
        }

        @Override
        public SnapshotAction<CustomerTotals> determineAction(CustomerTotals snapshot, CustomerId identity, List<EventEnvelope<?>> events) {
            var last = events.get(events.size() - 1).data();
            if (last instanceof OrderRefunded) {
                return snapshot != null ? SnapshotAction.delete(snapshot) : SnapshotAction.nothing(null);
            }
            var totals = snapshot != null ? snapshot : new CustomerTotals();
            totals.total = ((OrderPlaced) last).amount();
            return SnapshotAction.store(totals);
        }
    }

    private final CustomerId alice = new CustomerId(UUID.randomUUID());
    private final CustomerId bob = new CustomerId(UUID.randomUUID());

    private static StreamAction started(String tenantId, Object... data) {
        var events = new Event<?>[data.length];
        for (int i = 0; i < data.length; i++) events[i] = Event.of(data[i]);
        return StreamAction.start(UUID.randomUUID(), events).tenantId(tenantId);
    }

    @Test
    void the_projection_describes_itself() {
        var projection = new CustomerTotalsProjection();
        projection.assembleAndAssertValidity();

        assertEquals(CustomerTotals.class, projection.aggregateType());
        assertEquals(CustomerId.class, projection.identityType());
        assertEquals("CustomerTotals", projection.name());
        assertEquals(List.of(new ShardName("CustomerTotals", "All", 1)), projection.shardNames());
        assertTrue(projection.allEventTypes().containsAll(List.of(Shipment.class, CustomerClosed.class)));

        // function rules cannot be inverted, so one customer's events are found by scanning or by the slice index
        assertEquals(IdentityAccessClass.SCAN_ONLY, projection.identityAccess().accessClass());
        projection.options().useSliceIndex();
        assertEquals(IdentityAccessClass.SLICE_INDEX, projection.identityAccess().accessClass());
    }

    @Test
    void a_projection_with_no_rule_or_nothing_that_applies_events_is_refused() {
        class NoRules extends MultiStreamProjection<CustomerTotals, CustomerId> {
            @Override
            public CustomerTotals evolve(CustomerTotals snapshot, CustomerId id, EventEnvelope<?> event) { return snapshot; }
        }

        class NoMethods extends MultiStreamProjection<CustomerTotals, CustomerId> {
            NoMethods() {
                identity(OrderPlaced.class, OrderPlaced::customer);
            }
        }

        assertThrows(InvalidProjectionException.class, () -> new NoRules().assembleAndAssertValidity());
        assertThrows(InvalidProjectionException.class, () -> new NoMethods().assembleAndAssertValidity());
    }

    @Test
    void a_page_of_the_daemon_is_sliced_by_tenant_and_customer() {
        var projection = new CustomerTotalsProjection();
        var events = new ArrayList<EventEnvelope<?>>(List.of(
                Event.of(new OrderPlaced(alice, 10)).tenantId("red").sequence(1),
                Event.of(new Shipment(List.of(new Parcel(alice, 2), new Parcel(bob, 5), new Parcel(alice, 1)))).tenantId("red").sequence(2),
                Event.of(new OrderPlaced(alice, 4)).tenantId("blue").sequence(3)));

        var range = new EventRange(new ShardName("CustomerTotals"), 3).events(events);
        range.slice(projection.buildSlicer(null));

        assertEquals(2, range.groups().size());
        @SuppressWarnings("unchecked") var red = (SliceGroup<CustomerTotals, CustomerId>) range.groups().get(0);
        assertEquals("red", red.tenantId());
        assertEquals(3, red.findSlice(alice).count());
        assertEquals(1, red.findSlice(bob).count());
    }

    @Test
    void an_inline_pass_applies_stores_deletes_and_publishes() {
        var totals = new InMemoryStorage<CustomerTotals, CustomerId>() {
            @Override public void setIdentity(CustomerTotals document, CustomerId identity) { document.id = identity; }
        };
        var closing = new CustomerTotals();
        totals.documents.put(bob, closing);

        var sink = new Sink();
        var operations = new Operations(Map.of(CustomerTotals.class, totals), sink);

        var projection = new CustomerTotalsProjection();
        projection.assembleAndAssertValidity();
        projection.apply(operations, List.of(
                started("red", new OrderPlaced(alice, 10), new CustomerNamed(alice, "alice"), new OrderRefunded(alice, 3)),
                started("red", new Shipment(List.of(new Parcel(alice, 2), new Parcel(alice, 1))), new CustomerClosed(bob))));

        var stored = totals.documents.get(alice);
        assertEquals(7, stored.total);
        assertEquals(3, stored.weight);
        assertEquals(alice, stored.id);
        // the inline pass does not enrich, as in JasperFx: enrichment is a step of the daemon's pass (next test)
        assertNull(stored.name);

        assertFalse(totals.documents.containsKey(bob));
        assertEquals(List.of(bob), totals.deleted);

        assertEquals(List.of(new TotalChanged(alice, 7)), sink.messages);
    }

    @Test
    void the_daemons_steps_slice_enrich_and_apply() {
        var totals = new InMemoryStorage<CustomerTotals, CustomerId>();
        var customers = new InMemoryStorage<Customer, String>();
        customers.documents.put("alice", new Customer("alice", "Alice Example"));
        var operations = new Operations(Map.of(CustomerTotals.class, totals, Customer.class, customers), new Sink());

        var projection = new CustomerTotalsProjection();
        var range = new EventRange(new ShardName("CustomerTotals"), 2).events(new ArrayList<>(List.of(
                Event.of(new OrderPlaced(alice, 10)).tenantId("red").sequence(1),
                Event.of(new CustomerNamed(alice, "alice")).tenantId("red").sequence(2))));
        range.slice(projection.buildSlicer(operations));

        @SuppressWarnings("unchecked") var group = (SliceGroup<CustomerTotals, CustomerId>) range.groups().get(0);
        group.operations(operations);
        projection.enrichEvents(group, operations);

        var slice = group.findSlice(alice);
        assertEquals("Alice Example", References.tryFind(slice.events(), Customer.class).name());

        var action = projection.determineAction(operations, null, alice, totals, slice.events());
        assertEquals(SnapshotAction.store(action.snapshot()), action);
        assertEquals("Alice Example", action.snapshot().name);
        assertEquals(10, action.snapshot().total);
    }

    @Test
    void a_projection_can_decide_the_action_itself() {
        var totals = new InMemoryStorage<CustomerTotals, CustomerId>();
        totals.documents.put(bob, new CustomerTotals());
        var operations = new Operations(Map.of(CustomerTotals.class, totals), new Sink());

        var projection = new LastOrderProjection();
        projection.assembleAndAssertValidity();
        projection.apply(operations, List.of(
                started("red", new OrderPlaced(alice, 10), new OrderPlaced(alice, 25)),
                started("red", new OrderRefunded(bob, 1))));

        assertEquals(25, totals.documents.get(alice).total);
        assertEquals(List.of(bob), totals.deleted);
    }

    @Test
    void the_tenancy_of_the_grouping_is_a_setting() {
        var projection = new CustomerTotalsProjection();
        assertEquals(TenancyGrouping.RESPECT_TENANT, projection.tenancyGrouping());

        projection.tenancyGrouping(TenancyGrouping.ACROSS_TENANTS);
        var groups = projection.buildSlicer(null).slice(new ArrayList<>(List.of(
                Event.of(new OrderPlaced(alice, 10)).tenantId("red"), Event.of(new OrderPlaced(alice, 4)).tenantId("blue"))));

        assertEquals(1, groups.size());
        @SuppressWarnings("unchecked") var all = (SliceGroup<CustomerTotals, CustomerId>) groups.get(0);
        assertEquals(StorageConstants.DEFAULT_TENANT_ID, all.tenantId());
        assertEquals(2, all.findSlice(alice).count());
    }

    @Test
    void a_slice_is_usable_on_its_own() {
        var slice = new EventSlice<CustomerTotals, CustomerId>(alice, "red", List.of(Event.of(new OrderPlaced(alice, 10)).correlationId("flow")));
        slice.reference(new Customer("alice", "Alice Example"));
        slice.publishMessage(new TotalChanged(alice, 10));
        slice.appendEvent(new OrderRefunded(alice, 1));

        assertEquals("Alice Example", References.tryFind(slice.events(), Customer.class).name());
        // the slice is keyed by a wrapped Guid, so the raised event goes to that stream
        assertEquals(alice.value(), slice.raisedEvents().get(0).streamId());

        var sink = new Sink();
        slice.publishMessages(sink);
        assertEquals("flow", sink.metadata.get(0).correlationId());
    }

    // ---- what a store supplies

    static class InMemoryStorage<S, ID> implements ProjectionStorage<S, ID> {
        final Map<ID, S> documents = new LinkedHashMap<>();
        final List<ID> deleted = new ArrayList<>();

        @Override public String tenantId() { return StorageConstants.DEFAULT_TENANT_ID; }
        @Override public void setIdentity(S document, ID identity) { }
        @Override public ID identity(S document) { return null; }
        @Override public void hardDelete(S snapshot) { }
        @Override public void unDelete(S snapshot) { }
        @Override public void store(S snapshot) { }
        @Override public void delete(ID identity) { }
        @Override public void hardDelete(S snapshot, String tenantId) { }
        @Override public void unDelete(S snapshot, String tenantId) { }
        @Override public void store(S snapshot, ID id, String tenantId) { documents.put(id, snapshot); }
        @Override public void delete(ID identity, String tenantId) { documents.remove(identity); deleted.add(identity); }
        @Override public void storeProjection(S aggregate, EventEnvelope<?> lastEvent, AggregationScope scope) { }
        @Override public void archiveStream(ID sliceId, String tenantId) { }
        @Override public S load(ID id) { return documents.get(id); }

        @Override
        public Map<ID, S> loadMany(Collection<ID> identities) {
            var found = new LinkedHashMap<ID, S>();
            for (var id : identities) {
                if (documents.containsKey(id)) found.put(id, documents.get(id));
            }
            return found;
        }
    }

    static final class Sink implements MessageSink {
        final List<Object> messages = new ArrayList<>();
        final List<MessageMetadata> metadata = new ArrayList<>();

        @Override public void publish(Object message, String tenantId) { messages.add(message); }

        @Override
        public void publish(Object message, MessageMetadata messageMetadata) {
            messages.add(message);
            metadata.add(messageMetadata);
        }
    }

    record Operations(Map<Class<?>, ProjectionStorage<?, ?>> storages, MessageSink sink) implements StorageOperations {
        @Override
        @SuppressWarnings("unchecked")
        public <S, ID> ProjectionStorage<S, ID> fetchProjectionStorage(Class<S> documentType, String tenantId) {
            return (ProjectionStorage<S, ID>) storages.get(documentType);
        }

        @Override public boolean enableSideEffectsOnInlineProjections() { return true; }
        @Override public MessageSink messageSink() { return sink; }
        @Override public <T> T load(Class<T> type, Object id) { return null; }
        @Override public void close() { }
    }
}
