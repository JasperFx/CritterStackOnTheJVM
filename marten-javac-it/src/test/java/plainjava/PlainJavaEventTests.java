package plainjava;

import net.jasperfx.projections.ProjectionSession;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletableFuture;
import net.jasperfx.ConcurrencyException;
import net.jasperfx.events.EmptyEventStreamException;
import net.jasperfx.events.Event;
import net.jasperfx.events.EventAppendMode;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventNamingStyle;
import net.jasperfx.events.EventQuery;
import net.jasperfx.events.EventQueryFilter;
import net.jasperfx.events.EventStream;
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException;
import net.jasperfx.events.ExistingStreamIdCollisionException;
import net.jasperfx.events.NonExistentStreamException;
import net.jasperfx.events.PagedEvents;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.StreamIdentity;
import net.jasperfx.events.StreamState;
import net.jasperfx.events.TenancyStyle;
import net.jasperfx.events.Tombstone;
import net.jasperfx.marten.BatchResult;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QueryBatch;
import net.jasperfx.marten.QueryPlan;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.events.BatchEvents;
import net.jasperfx.marten.events.EventStoreOperations;
import net.jasperfx.marten.events.FetchStreamPlan;
import net.jasperfx.marten.events.FetchStreamStatePlan;
import net.jasperfx.marten.events.MandatoryStreamTypeAppendException;
import net.jasperfx.marten.events.QueryEventStore;
import net.jasperfx.marten.events.StreamTypeMissingException;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.SingleStreamProjection;
import net.jasperfx.weasel.StoreObserver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #8, the Java path: plain Java (javac, no Kotlin compiler and no annotation processor) starts streams, appends to
 * them, reads them and aggregates them live through {@code session.getEvents()}. Every call that takes events is an
 * overload Java can call, with the events one by one or as a collection, and the aggregate is built by an explicit
 * {@code evolve}: the path every language has. The fetches for writing return a handle Java reads and appends
 * through, for an aggregate built live and for one kept inline. The reads (#44) are overloads too: a stream within
 * its bounds, a stream's state as a record, and one event by its id, with or without its type. Under conjoined
 * tenancy an event is loaded by its id by a session of its own tenant only (#47).
 */
class PlainJavaEventTests {
    private static final Instant NOW = Instant.parse("2026-05-06T07:08:09.123456Z");
    private static DocumentStore store;
    private static DocumentStore keyedStore;
    private static DocumentStore inlineStore;

    public static class RideRequested {
        public String rider;
        public RideRequested() { }
        public RideRequested(String rider) { this.rider = rider; }
    }

    public static class RideExtended {
        public int kilometres;
        public RideExtended() { }
        public RideExtended(int kilometres) { this.kilometres = kilometres; }
    }

    public static class RideCancelled { }

    /** The aggregate: a plain class with an id the store writes the stream's id to. */
    public static class Ride {
        public UUID id;
        public String rider;
        public int kilometres;
    }

    public static class RideProjection extends SingleStreamProjection<Ride, UUID, Object> {
        @Override
        public Ride evolve(Ride snapshot, UUID id, EventEnvelope<?> event) {
            Object data = event.data();
            if (data instanceof RideRequested requested) {
                Ride ride = new Ride();
                ride.rider = requested.rider;
                return ride;
            }
            if (data instanceof RideExtended extended && snapshot != null) snapshot.kilometres += extended.kilometres;
            if (data instanceof RideCancelled) return null;
            return snapshot;
        }
    }

    /** The same for a store whose streams are named by a string. */
    public static class KeyedRide {
        public String id;
        public int kilometres;
    }

    public static class KeyedRideProjection extends SingleStreamProjection<KeyedRide, String, Object> {
        @Override
        public KeyedRide evolve(KeyedRide snapshot, String id, EventEnvelope<?> event) {
            KeyedRide ride = snapshot == null ? new KeyedRide() : snapshot;
            if (event.data() instanceof RideExtended extended) ride.kilometres += extended.kilometres;
            return ride;
        }
    }

    /** A snapshot kept as a document in the commit of its events: a plain class with a version member the store fills. */
    public static class RideSummary {
        public UUID id;
        public long version;
        public String rider;
        public int kilometres;
    }

    public static class RideSummaryProjection extends SingleStreamProjection<RideSummary, UUID, Object> {
        @Override
        public RideSummary evolve(RideSummary snapshot, UUID id, EventEnvelope<?> event) {
            Object data = event.data();
            if (data instanceof RideRequested requested) {
                RideSummary summary = new RideSummary();
                summary.rider = requested.rider;
                return summary;
            }
            if (data instanceof RideExtended extended && snapshot != null) snapshot.kilometres += extended.kilometres;
            if (data instanceof RideCancelled) return null;
            return snapshot;
        }
    }

    /** A strong-typed id: a record wrapping the stream's id. The aggregate's id member is of this type. */
    public record ParcelId(UUID value) {}

    /** An aggregate with a strong-typed id, kept inline: the store wraps the stream's id for it, live and in the document. */
    public static class Parcel {
        public ParcelId id;
        public int version;
        public int kilometres;
    }

    public static class ParcelProjection extends SingleStreamProjection<Parcel, ParcelId, Object> {
        @Override
        public Parcel evolve(Parcel snapshot, ParcelId id, EventEnvelope<?> event) {
            Parcel parcel = snapshot == null ? new Parcel() : snapshot;
            if (event.data() instanceof RideExtended extended) parcel.kilometres += extended.kilometres;
            return parcel;
        }
    }

    /** A document a projection reads through the session it is handed. */
    public static class RiderProfile {
        public String id;
        public String city;
        public RiderProfile() { }
        public RiderProfile(String id, String city) { this.id = id; this.city = city; }
    }

    /** What the asynchronous projection keeps: the rider's city, read from a document, and the last event's metadata. */
    public static class RideAudit {
        public UUID id;
        public long version;
        public String city;
        public int events;
        public UUID lastEventId;
        public Instant lastEventAt;
    }

    /**
     * The asynchronous path a Java caller has: {@code evolveAsync}, handed the event in its wrapper and a session,
     * completing on another thread. The store waits for each event's stage before it applies the next.
     */
    public static class RideAuditProjection extends SingleStreamProjection<RideAudit, UUID, Object> {
        @Override
        public CompletionStage<RideAudit> evolveAsync(RideAudit snapshot, UUID id, ProjectionSession session, EventEnvelope<?> event) {
            if (event.data() instanceof RideCancelled) return CompletableFuture.completedFuture(null);
            return CompletableFuture.supplyAsync(() -> {
                RideAudit audit = snapshot == null ? new RideAudit() : snapshot;
                if (event.data() instanceof RideRequested requested) {
                    RiderProfile profile = session.load(RiderProfile.class, requested.rider);
                    audit.city = profile == null ? null : profile.city;
                }
                audit.events++;
                audit.lastEventId = event.id();
                audit.lastEventAt = event.timestamp();
                return audit;
            });
        }
    }

    private static PGSimpleDataSource dataSource() {
        boolean pg15 = "15".equals(System.getProperty("spike.pg"));
        String database = System.getenv("SPIKE_DATABASE") == null || System.getenv("SPIKE_DATABASE").isBlank() ? "spike" : System.getenv("SPIKE_DATABASE");
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl("jdbc:postgresql://localhost:" + (pg15 ? 15433 : 15432) + "/" + database);
        ds.setUser("postgres");
        ds.setPassword("postgres");
        ds.setOptions("-c idle_in_transaction_session_timeout=60000");
        return ds;
    }

    @BeforeAll
    static void buildTheStores() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_events cascade");
            statement.execute("drop schema if exists plain_java_events_keyed cascade");
            statement.execute("drop schema if exists plain_java_events_inline cascade");
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events")
            .events(events -> events
                .addEventType(RideRequested.class)
                .addEventTypes(List.of(RideExtended.class, RideCancelled.class))
                .mapEventType(RideCancelled.class, "ride_called_off")
                .streamIdType(RideId.class)
                .clock(Clock.fixed(NOW, ZoneOffset.UTC)))
            .projections(projections -> projections.add(new RideProjection(), ProjectionLifecycle.LIVE))
            .buildStore();
        keyedStore = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events_keyed")
            .events(events -> events.streamIdentity(StreamIdentity.AS_STRING))
            .projections(projections -> projections.add(KeyedRide.class, new KeyedRideProjection(), ProjectionLifecycle.LIVE))
            .buildStore();
        inlineStore = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events_inline")
            .projections(projections -> projections
                .add(new RideSummaryProjection(), ProjectionLifecycle.INLINE)
                .add(new ParcelProjection(), ProjectionLifecycle.INLINE)
                .add(new RideAuditProjection(), ProjectionLifecycle.INLINE))
            .buildStore();
    }

    // ------------------------------------------------------------ #43: the Quick append mode and the exclusive lock

    @Test
    void the_quick_append_mode_and_the_exclusive_lock_are_set_through_the_builder() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_events_quick cascade");
        }
        Instant given = Instant.parse("2001-02-03T04:05:06Z");
        DocumentStore quick = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events_quick")
            .events(events -> events.appendMode(EventAppendMode.QUICK).useExclusiveLockOnConcurrentAppends(true))
            .buildStore();
        try {
            assertEquals(EventAppendMode.QUICK, quick.getOptions().getEvents().getAppendMode());
            assertTrue(quick.getOptions().getEvents().getUseExclusiveLockOnConcurrentAppends());
            UUID id = UUID.randomUUID();
            try (DocumentSession session = quick.lightweightSession()) {
                // a start keeps the timestamp an event was given, an append carries the server's
                StreamAction started = session.getEvents().startStream(Ride.class, id, new RideRequested("ann"), new RideExtended(1));
                started.events().get(0).atTimestamp(given);
                session.saveChanges();
                assertEquals(Arrays.asList(1L, 2L), started.events().stream().map(EventEnvelope::sequence).collect(Collectors.toList()));

                StreamAction appended = session.getEvents().append(id, new RideExtended(2));
                appended.events().get(0).atTimestamp(given);
                session.saveChanges();

                List<EventEnvelope<?>> read = session.getEvents().fetchStream(id);
                assertEquals(Arrays.asList(1L, 2L, 3L), versions(read));
                assertEquals(given, read.get(0).timestamp());
                assertTrue(read.get(2).timestamp().isAfter(given), "the server stamped the append: " + read.get(2).timestamp());
            }
        } finally {
            quick.close();
        }
        // there is no rich append on the JVM
        assertThrows(IllegalArgumentException.class, () -> StoreOptions.builder(dataSource()).events(events -> events.appendMode(EventAppendMode.RICH)));
    }

    // ------------------------------------------------------------ #43: the guards on a stream's identity and type

    @Test
    void a_store_that_asks_every_new_stream_for_its_type_refuses_a_start_and_an_append_without_one() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_events_typed cascade");
        }
        DocumentStore typed = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events_typed")
            .events(events -> events.useMandatoryStreamTypeDeclaration(true))
            .buildStore();
        try {
            assertTrue(typed.getOptions().getEvents().getUseMandatoryStreamTypeDeclaration());
            UUID id = UUID.randomUUID();
            try (DocumentSession session = typed.lightweightSession()) {
                assertThrows(StreamTypeMissingException.class, () -> session.getEvents().startStream(id, new RideRequested("ann")));
                session.getEvents().append(id, new RideExtended(1));
                NonExistentStreamException refused = assertThrows(NonExistentStreamException.class, session::saveChanges);
                assertEquals(id, refused.id());
                assertTrue(refused instanceof MandatoryStreamTypeAppendException);
            }
            try (DocumentSession session = typed.lightweightSession()) {
                // an append that declares its stream type starts the stream
                session.getEvents().append(id, new RideRequested("ann")).aggregateType(Ride.class);
                session.saveChanges();
                session.getEvents().append(id, new RideExtended(2));
                session.saveChanges();
                assertEquals(Arrays.asList(1L, 2L), versions(session.getEvents().fetchStream(id)));
            }
        } finally {
            typed.close();
        }
    }

    @Test
    void the_guards_on_a_streams_identity_are_ordinary_java_exceptions() {
        try (DocumentSession session = store.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            assertThrows(IllegalArgumentException.class, () -> events.startStream(new UUID(0L, 0L), new RideRequested("ann")));
            assertThrows(IllegalArgumentException.class, () -> events.append(new UUID(0L, 0L), new RideExtended(1)));
            assertThrows(IllegalStateException.class, () -> events.append("a-key", new RideExtended(1)));
            assertTrue(events.fetchStream(new UUID(0L, 0L)).isEmpty());
        }
        try (DocumentSession session = keyedStore.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            assertThrows(IllegalArgumentException.class, () -> events.startStream("", new RideRequested("ann")));
            assertThrows(IllegalArgumentException.class, () -> events.append("", new RideExtended(1)));
            assertThrows(IllegalStateException.class, () -> events.append(UUID.randomUUID(), new RideExtended(1)));
            assertTrue(events.fetchStream("").isEmpty());
            // a null key is the language's refusal, at the call
            assertThrows(NullPointerException.class, () -> events.append((String) null, new RideExtended(1)));
        }
    }

    // ------------------------------------------------------------ #43: a stream id of the application's own type

    /** A stream id of the application's own: a record over the Guid, declared with events.streamIdType. */
    public record RideId(UUID value) {}

    /** An event shaped like one: a record with one UUID component. */
    public record RideReassigned(UUID driver) {}

    @Test
    void a_declared_record_names_the_stream_in_every_call_that_writes() {
        UUID value = UUID.randomUUID();
        RideId id = new RideId(value);
        assertEquals(List.of(RideId.class), store.getOptions().getEvents().getStreamIdTypes());
        try (DocumentSession session = store.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            assertEquals(value, events.startStream(Ride.class, id, new RideRequested("kit")).id());
            session.saveChanges();
            events.append(id, new RideExtended(1));
            events.append(id, List.of(new RideExtended(2)));
            session.saveChanges();
            // an int, an Integer, a long and a Long name the version here too
            int asInt = 4;
            Long boxedLong = 5L;
            assertEquals(3L, events.appendExpectingVersion(id, asInt, new RideExtended(3)).expectedVersionOnServer());
            session.saveChanges();
            assertEquals(4L, events.appendExpectingVersion(id, boxedLong, List.of(new RideExtended(4))).expectedVersionOnServer());
            session.saveChanges();
            events.appendOptimistic(id, new RideExtended(5));
            session.saveChanges();
            events.appendExclusive(id, List.of(new RideExtended(6)));
            session.saveChanges();
            // the stream is the one the plain UUID names
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L, 6L, 7L), versions(events.fetchStream(value)));
            // and an untyped start
            UUID other = UUID.randomUUID();
            assertEquals(other, events.startStream(new RideId(other), new RideRequested("lee")).id());
            Object held = UUID.randomUUID();
            events.startStream(held, List.of(new RideRequested("mo")));
            session.saveChanges();
            assertEquals(1, events.fetchStream((UUID) held).size());
        }
    }

    /** #44: what the writes take, the reads take, alone, in a batch and as a plan. */
    @Test
    void a_declared_record_names_the_stream_in_every_read() {
        UUID value = UUID.randomUUID();
        RideId id = new RideId(value);
        try (DocumentSession session = store.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            events.startStream(Ride.class, id, new RideRequested("kit"), new RideExtended(1), new RideExtended(2));
            session.saveChanges();

            assertEquals(Arrays.asList(1L, 2L, 3L), versions(events.fetchStream(id)));
            assertEquals(Arrays.asList(1L, 2L), versions(events.fetchStream(id, 2)));
            assertEquals(Arrays.asList(2L, 3L), versions(events.fetchStream(id, 0, null, 2)));
            StreamState state = events.fetchStreamState(id);
            assertEquals(3L, state.version());
            assertEquals(value, state.id());
            assertEquals(events.fetchStreamState(value), state);
            Ride ride = events.aggregateStream(Ride.class, id);
            assertEquals(value, ride.id);
            assertEquals(events.aggregateStream(Ride.class, value).rider, ride.rider);

            // in a batch, and as a plan
            QueryBatch batch = session.createBatchQuery();
            BatchResult<List<EventEnvelope<?>>> batched = batch.getEvents().fetchStream(id, 2);
            BatchResult<StreamState> batchedState = batch.getEvents().fetchStreamState(id);
            BatchResult<List<EventEnvelope<?>>> planned = batch.queryByPlan(new FetchStreamPlan(id, 0, null, 3));
            batch.execute();
            assertEquals(Arrays.asList(1L, 2L), versions(batched.get()));
            assertEquals(3L, batchedState.get().version());
            assertEquals(Arrays.asList(3L), versions(planned.get()));
            assertEquals(3L, session.queryByPlan(new FetchStreamStatePlan(id)).version());
            assertEquals(3, session.queryByPlan(new FetchStreamPlan(id)).size());

            // a value that is no stream id compiles here and is refused at the call: an event, a number, a list
            IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> events.fetchStream(new RideReassigned(value)));
            assertTrue(refused.getMessage().startsWith("A plainjava.PlainJavaEventTests$RideReassigned was given where the stream id is expected."),
                refused.getMessage());
            assertFalse(refused.getMessage().contains(value.toString()), refused.getMessage());
            assertThrows(IllegalArgumentException.class, () -> events.fetchStream(2));
            assertThrows(IllegalArgumentException.class, () -> events.fetchStream(2, 3));
            assertThrows(IllegalArgumentException.class, () -> events.fetchStreamState(List.of(value)));
            assertThrows(IllegalArgumentException.class, () -> events.aggregateStream(Ride.class, 2));
            // a plain id held as an Object is taken
            Object held = value;
            assertEquals(3, events.fetchStream(held).size());
        }
    }

    @Test
    void a_call_that_leaves_the_stream_id_out_compiles_and_is_refused() {
        try (DocumentSession session = store.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            // each of these compiles: the first event stands where the stream id is expected
            IllegalArgumentException refused =
                assertThrows(IllegalArgumentException.class, () -> events.append(new RideExtended(1), new RideExtended(2)));
            assertTrue(refused.getMessage().startsWith("A plainjava.PlainJavaEventTests$RideExtended was given where the stream id is expected."),
                refused.getMessage());
            assertTrue(refused.getMessage().contains("events.streamIdType("), refused.getMessage());
            assertThrows(IllegalArgumentException.class, () -> events.append(new RideExtended(1)));
            assertThrows(IllegalArgumentException.class, () -> events.append(new RideReassigned(UUID.randomUUID()), new RideExtended(2)));
            assertThrows(IllegalArgumentException.class, () -> events.append(List.of(new RideExtended(1))));
            assertThrows(IllegalArgumentException.class, () -> events.startStream(Ride.class, new RideRequested("kit")));
            assertThrows(IllegalArgumentException.class, () -> events.startStream(Ride.class, new RideRequested("kit"), new RideExtended(1)));
            assertThrows(IllegalArgumentException.class, () -> events.startStream(new RideRequested("kit"), new RideExtended(1)));
            assertThrows(IllegalArgumentException.class, () -> events.appendOptimistic(new RideExtended(1), new RideExtended(2)));
            // the id among the events is refused too
            assertThrows(IllegalArgumentException.class, () -> events.append(UUID.randomUUID(), new RideId(UUID.randomUUID())));
            assertTrue(session.getPendingChanges().streams().isEmpty());
        }
        // a type that cannot name this store's streams is refused when the store is built
        assertThrows(IllegalArgumentException.class, () -> StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events_keyed")
            .events(events -> events.streamIdentity(StreamIdentity.AS_STRING).streamIdType(RideId.class))
            .buildStore());
    }

    // ------------------------------------------------------------ #43: appends that name a version or a lock

    @Test
    void an_append_names_the_version_the_stream_is_to_be_at_with_the_events_one_by_one_or_as_a_collection() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(Ride.class, id, new RideRequested("kit"));
            session.saveChanges();
        }
        // every numeric form Java has for the version picks the same method: an int, an Integer, a long, a Long
        int asInt = 2;
        Integer boxedInt = 3;
        long asLong = 4L;
        Long boxedLong = 6L;
        try (DocumentSession session = store.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            StreamAction action = events.appendExpectingVersion(id, asInt, new RideExtended(1));
            assertEquals(1L, action.expectedVersionOnServer());
            session.saveChanges();
            events.appendExpectingVersion(id, boxedInt, new RideExtended(2));
            session.saveChanges();
            events.appendExpectingVersion(id, asLong, List.of(new RideExtended(3)));
            session.saveChanges();
            events.appendExpectingVersion(id, boxedLong, new RideExtended(4), new RideExtended(5));
            session.saveChanges();
        }
        try (QuerySession session = store.querySession()) {
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L, 6L), versions(session.getEvents().fetchStream(id)));
            assertEquals(15, session.getEvents().aggregateStream(Ride.class, id).kilometres);
        }

        // a version the stream is not at fails the save, and a version below the events appended fails the call
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().appendExpectingVersion(id, 9, new RideExtended(1));
            EventStreamUnexpectedMaxEventIdException refused = assertThrows(EventStreamUnexpectedMaxEventIdException.class, session::saveChanges);
            assertEquals(id, refused.id());
        }
        try (DocumentSession session = store.lightweightSession()) {
            assertThrows(IllegalArgumentException.class,
                () -> session.getEvents().appendExpectingVersion(id, 1, new RideExtended(1), new RideExtended(2)));
        }
    }

    /**
     * A call refused for an expected version below its events leaves the session as it was (#43): nothing of it is
     * pending, and a later save writes nothing of it. Marten 10.7.0 stores the refused call's events at the next
     * save (measured); the JVM checks before the events join the session.
     */
    @Test
    void an_append_refused_for_an_impossible_version_leaves_nothing_in_the_session() {
        // a stored stream
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(Ride.class, id, new RideRequested("kit"), new RideExtended(1));
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession()) {
            assertThrows(IllegalArgumentException.class,
                () -> session.getEvents().appendExpectingVersion(id, 1, new RideExtended(2), new RideExtended(3)));
            assertThrows(IllegalArgumentException.class,
                () -> session.getEvents().appendExpectingVersion(id, 1, List.of(new RideExtended(2), new RideExtended(3))));
            // a negative version
            assertThrows(IllegalArgumentException.class, () -> session.getEvents().appendExpectingVersion(id, -1, new RideExtended(2)));
            assertTrue(session.getPendingChanges().streams().isEmpty());
            session.saveChanges();
        }
        // an earlier plain append in the same session stays pending and is saved, without the refused event
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().append(id, new RideExtended(4));
            assertThrows(IllegalArgumentException.class, () -> session.getEvents().appendExpectingVersion(id, 1, new RideExtended(8)));
            StreamAction pending = session.getPendingChanges().streams().get(0);
            assertEquals(1, pending.events().size());
            assertNull(pending.expectedVersionOnServer());
            session.saveChanges();
        }
        // a stream that is not stored
        UUID missing = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            assertThrows(IllegalArgumentException.class,
                () -> session.getEvents().appendExpectingVersion(missing, 1, new RideRequested("mia"), new RideExtended(1)));
            assertTrue(session.getPendingChanges().streams().isEmpty());
            session.saveChanges();
        }
        try (QuerySession session = store.querySession()) {
            assertEquals(Arrays.asList(1L, 2L, 3L), versions(session.getEvents().fetchStream(id)));
            assertEquals(5, session.getEvents().aggregateStream(Ride.class, id).kilometres);
            assertTrue(session.getEvents().fetchStream(missing).isEmpty());
        }

        // and the same for a stream named by a string
        String key = "ride/" + UUID.randomUUID();
        String missingKey = key + "/missing";
        try (DocumentSession session = keyedStore.lightweightSession()) {
            session.getEvents().startStream(KeyedRide.class, key, new RideRequested("mia"), new RideExtended(1));
            session.saveChanges();
        }
        try (DocumentSession session = keyedStore.lightweightSession()) {
            assertThrows(IllegalArgumentException.class,
                () -> session.getEvents().appendExpectingVersion(key, 1, new RideExtended(2), new RideExtended(3)));
            assertThrows(IllegalArgumentException.class, () -> session.getEvents().appendExpectingVersion(key, -1, new RideExtended(2)));
            assertThrows(IllegalArgumentException.class,
                () -> session.getEvents().appendExpectingVersion(missingKey, 1, new RideRequested("mia"), new RideExtended(1)));
            assertTrue(session.getPendingChanges().streams().isEmpty());
            session.getEvents().append(key, new RideExtended(4));
            assertThrows(IllegalArgumentException.class, () -> session.getEvents().appendExpectingVersion(key, 1, new RideExtended(8)));
            assertEquals(1, session.getPendingChanges().streams().get(0).events().size());
            session.saveChanges();
        }
        try (QuerySession session = keyedStore.querySession()) {
            assertEquals(Arrays.asList(1L, 2L, 3L), versions(session.getEvents().fetchStream(key)));
            assertEquals(5, session.getEvents().aggregateStream(KeyedRide.class, key).kilometres);
            assertTrue(session.getEvents().fetchStream(missingKey).isEmpty());
        }
    }

    @Test
    void an_append_at_the_version_read_now_is_optimistic_or_exclusive() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(Ride.class, id, new RideRequested("lou"));
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession()) {
            StreamAction action = session.getEvents().appendOptimistic(id, new RideExtended(1), new RideExtended(2));
            assertEquals(1L, action.expectedVersionOnServer());
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().appendOptimistic(id, List.of(new RideExtended(3)));
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession()) {
            // the stream's row is locked from this call until the save
            StreamAction action = session.getEvents().appendExclusive(id, new RideExtended(4));
            assertEquals(4L, action.expectedVersionOnServer());
            session.saveChanges();
            session.getEvents().appendExclusive(id, List.of(new RideExtended(5)));
            session.saveChanges();
        }
        try (QuerySession session = store.querySession()) {
            assertEquals(15, session.getEvents().aggregateStream(Ride.class, id).kilometres);
        }

        // a writer that committed since the version was read fails the optimistic save
        try (DocumentSession mine = store.lightweightSession(); DocumentSession theirs = store.lightweightSession()) {
            mine.getEvents().appendOptimistic(id, new RideExtended(1));
            theirs.getEvents().append(id, new RideExtended(1));
            theirs.saveChanges();
            assertThrows(EventStreamUnexpectedMaxEventIdException.class, mine::saveChanges);
        }

        // and both need the stream to be stored
        UUID missing = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            NonExistentStreamException refused = assertThrows(NonExistentStreamException.class,
                () -> session.getEvents().appendOptimistic(missing, new RideExtended(1)));
            assertEquals(missing, refused.id());
            assertThrows(NonExistentStreamException.class, () -> session.getEvents().appendExclusive(missing, new RideExtended(1)));
            assertTrue(session.getPendingChanges().streams().isEmpty());
        }
    }

    @Test
    void a_stream_named_by_a_string_takes_the_appends_that_name_a_version_or_a_lock() {
        String key = "ride/" + UUID.randomUUID();
        try (DocumentSession session = keyedStore.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            events.startStream(KeyedRide.class, key, new RideRequested("mia"));
            session.saveChanges();
            events.appendExpectingVersion(key, 2, new RideExtended(1));
            session.saveChanges();
            events.appendExpectingVersion(key, 3L, List.of(new RideExtended(2)));
            session.saveChanges();
            events.appendOptimistic(key, new RideExtended(3));
            session.saveChanges();
            events.appendOptimistic(key, List.of(new RideExtended(4)));
            session.saveChanges();
            events.appendExclusive(key, new RideExtended(5));
            session.saveChanges();
            events.appendExclusive(key, List.of(new RideExtended(6)));
            session.saveChanges();
            assertThrows(NonExistentStreamException.class, () -> events.appendOptimistic(key + "/missing", new RideExtended(1)));
        }
        try (QuerySession session = keyedStore.querySession()) {
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L, 6L, 7L), versions(session.getEvents().fetchStream(key)));
            assertEquals(21, session.getEvents().aggregateStream(KeyedRide.class, key).kilometres);
        }
    }

    @Test
    void a_number_a_text_an_id_or_a_flag_handed_over_as_an_event_is_refused_at_the_call() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            // the slip the guard is for: the version handed to the plain append, where it would be an event
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> events.append(id, 3, new RideExtended(1)));
            assertTrue(refused.getMessage().contains("java.lang.Integer"), refused.getMessage());
            assertThrows(IllegalArgumentException.class, () -> events.append(id, 3L));
            assertThrows(IllegalArgumentException.class, () -> events.startStream(id, "ride"));
            assertThrows(IllegalArgumentException.class, () -> events.startStream(Ride.class, id, UUID.randomUUID()));
            assertThrows(IllegalArgumentException.class, () -> events.append(id, List.of(true)));
            assertThrows(IllegalArgumentException.class, () -> events.appendExpectingVersion(id, 1, 'x'));
        }
    }

    @Test
    void a_collection_among_the_events_of_a_call_is_refused_and_a_collection_of_events_is_stored() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            // a list among the events one by one: it would be one event
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> events.append(id, new RideRequested("ann"), List.of(new RideExtended(1))));
            assertTrue(refused.getMessage().contains("An event cannot be a collection"), refused.getMessage());
            assertThrows(IllegalArgumentException.class, () -> events.startStream(Ride.class, id, new RideRequested("ann"), List.of(new RideExtended(1))));
            assertThrows(IllegalArgumentException.class, () -> events.startStream(Ride.class, id, (Object) List.of(new RideRequested("ann"))));
            assertThrows(IllegalArgumentException.class, () -> events.append(id, new RideRequested("ann"), Map.of("km", 1)));
            assertThrows(IllegalArgumentException.class, () -> events.append(id, new RideRequested("ann"), new Object[] {new RideExtended(1)}));
            assertThrows(IllegalArgumentException.class, () -> events.appendExpectingVersion(id, 2, new RideRequested("ann"), List.of(new RideExtended(1))));
            // a collection whose element is a collection
            assertThrows(IllegalArgumentException.class, () -> events.append(id, List.of(new RideRequested("ann"), List.of(new RideExtended(1)))));
            assertTrue(session.getPendingChanges().streams().isEmpty());

            // the two ways the message names: a collection of events, and the events one by one (an array is that)
            events.startStream(Ride.class, id, List.of(new RideRequested("ann"), new RideExtended(5)));
            events.append(id, new Object[] {new RideExtended(7), new RideExtended(9)});
            session.saveChanges();
        }
        try (QuerySession query = store.querySession()) {
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), versions(query.getEvents().fetchStream(id)));
        }
    }

    private static List<Long> versions(List<EventEnvelope<?>> events) {
        return events.stream().map(EventEnvelope::version).collect(Collectors.toList());
    }

    @Test
    void a_stream_is_started_appended_to_read_and_aggregated() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            StreamAction started = events.startStream(Ride.class, id, new RideRequested("ann"), new RideExtended(5));
            session.saveChanges();
            assertEquals(Arrays.asList(1L, 2L), started.events().stream().map(e -> e.version()).collect(Collectors.toList()));
            assertEquals(NOW, started.events().get(0).timestamp());

            StreamAction appended = events.append(id, new RideExtended(7));
            session.saveChanges();
            assertEquals(3L, appended.events().get(0).version());
        }

        try (QuerySession session = store.querySession()) {
            QueryEventStore events = session.getEvents();
            List<EventEnvelope<?>> stream = events.fetchStream(id);
            assertEquals(Arrays.asList(1L, 2L, 3L), versions(stream));
            assertEquals(Arrays.asList("ride_requested", "ride_extended", "ride_extended"),
                stream.stream().map(EventEnvelope::eventTypeName).collect(Collectors.toList()));
            assertEquals("ann", ((RideRequested) stream.get(0).data()).rider);
            assertEquals(NOW, stream.get(2).timestamp());

            Ride ride = events.aggregateStream(Ride.class, id);
            assertEquals("ann", ride.rider);
            assertEquals(12, ride.kilometres);
            assertEquals(id, ride.id);
            assertNull(events.aggregateStream(Ride.class, UUID.randomUUID()));
        }
    }

    @Test
    void every_call_that_takes_events_takes_them_one_by_one_or_as_a_collection() {
        UUID typed = UUID.randomUUID();
        UUID untyped = UUID.randomUUID();
        UUID untypedList = UUID.randomUUID();
        UUID generated;
        UUID generatedList;
        try (DocumentSession session = store.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            events.startStream(Ride.class, typed, List.of(new RideRequested("bob"), new RideExtended(1)));
            events.startStream(untyped, new RideRequested("cat"));
            events.startStream(untypedList, List.of(new RideRequested("dan")));
            generated = events.startNewStream(Ride.class, new RideRequested("eve")).id();
            generatedList = events.startNewStream(Ride.class, List.of(new RideRequested("fay"), new RideCancelled())).id();
            events.append(typed, List.of(new RideExtended(2), new RideExtended(3)));
            assertEquals(5, session.getPendingChanges().streams().size(), "an append joins the stream the session already has");
            session.saveChanges();
        }

        try (QuerySession session = store.querySession()) {
            QueryEventStore events = session.getEvents();
            assertEquals(6, events.aggregateStream(Ride.class, typed).kilometres);
            assertEquals("cat", events.aggregateStream(Ride.class, untyped).rider);
            assertEquals("dan", events.aggregateStream(Ride.class, untypedList).rider);
            assertEquals("eve", events.aggregateStream(Ride.class, generated).rider);
            // the last event deletes the aggregate, and it was stored under the alias the store was given
            assertNull(events.aggregateStream(Ride.class, generatedList));
            assertEquals("ride_called_off", events.fetchStream(generatedList).get(1).eventTypeName());
        }
    }

    @Test
    void a_start_with_no_event_and_a_start_of_a_stored_stream_are_refused() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            assertThrows(EmptyEventStreamException.class, () -> session.getEvents().startStream(Ride.class, id));
            session.getEvents().startStream(Ride.class, id, new RideRequested("gil"));
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(Ride.class, id, new RideRequested("hal"));
            ExistingStreamIdCollisionException refused = assertThrows(ExistingStreamIdCollisionException.class, session::saveChanges);
            assertEquals(id, refused.id());
            assertEquals(Ride.class, refused.aggregateType());
        }
    }

    @Test
    void a_stream_named_by_a_string_takes_the_same_calls() {
        String key = "ride/" + UUID.randomUUID();
        String untyped = "ride/" + UUID.randomUUID();
        try (DocumentSession session = keyedStore.lightweightSession()) {
            EventStoreOperations events = session.getEvents();
            events.startStream(KeyedRide.class, key, new RideRequested("ida"), new RideExtended(4));
            events.startStream(KeyedRide.class, key + "/list", List.of(new RideExtended(9)));
            events.startStream(untyped, new RideExtended(1));
            events.startStream(untyped + "/list", List.of(new RideExtended(1)));
            String generated = events.startNewStream(KeyedRide.class, new RideExtended(2)).key();
            assertEquals(36, generated.length());
            session.saveChanges();
            events.append(key, new RideExtended(6));
            events.append(key, List.of(new RideExtended(10)));
            session.saveChanges();
        }
        try (QuerySession session = keyedStore.querySession()) {
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), versions(session.getEvents().fetchStream(key)));
            KeyedRide ride = session.getEvents().aggregateStream(KeyedRide.class, key);
            assertEquals(20, ride.kilometres);
            assertEquals(key, ride.id);
            assertEquals(9, session.getEvents().aggregateStream(KeyedRide.class, key + "/list").kilometres);
            assertTrue(session.getEvents().fetchStream("nobody").isEmpty());
        }
    }

    // ------------------------------------------------------------ #46: live aggregation within bounds

    @Test
    void a_stream_is_aggregated_up_to_a_version_or_a_time_onto_a_state_and_to_its_last_known_aggregate() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(Ride.class, id, new RideRequested("eve"), new RideExtended(3), new RideExtended(4), new RideCancelled());
            session.saveChanges();
        }
        try (QuerySession session = store.querySession()) {
            QueryEventStore events = session.getEvents();
            // every event: the last one ends the aggregate
            assertNull(events.aggregateStream(Ride.class, id));

            // up to a version
            Ride atThree = events.aggregateStream(Ride.class, id, 3);
            assertEquals(7, atThree.kilometres);
            assertEquals("eve", atThree.rider);
            assertEquals(id, atThree.id);
            // a version past the end of the stream is no version of it
            assertNull(events.aggregateStream(Ride.class, id, 9));

            // Marten's four bounds in Marten's order: version, timestamp, state, fromVersion. The store's clock is
            // fixed, so every event is at NOW
            assertEquals(3, events.aggregateStream(Ride.class, id, 2, NOW, null, 0).kilometres);
            assertNull(events.aggregateStream(Ride.class, id, 0, NOW.minusSeconds(1), null, 0));

            // onto a state, from a version: the events from 3 on, less the last
            Ride state = new Ride();
            state.rider = "kept";
            state.kilometres = 100;
            Ride evolved = events.aggregateStream(Ride.class, id, 3, null, state, 3);
            assertSame(state, evolved);
            assertEquals(104, evolved.kilometres);
            assertEquals("kept", evolved.rider);
            // no event in the bounds: the state, as it was handed over
            Ride untouched = new Ride();
            assertSame(untouched, events.aggregateStream(Ride.class, id, 0, null, untouched, 5));
            assertNull(untouched.id);

            // the last aggregate the stream had
            Ride lastKnown = events.aggregateStreamToLastKnown(Ride.class, id);
            assertEquals(7, lastKnown.kilometres);
            assertEquals(id, lastKnown.id);
            assertEquals(3, events.aggregateStreamToLastKnown(Ride.class, id, 2, null).kilometres);
            assertNull(events.aggregateStreamToLastKnown(Ride.class, id, 0, NOW.minusSeconds(1)));
            assertNull(events.aggregateStreamToLastKnown(Ride.class, id, 9, null));
            assertNull(events.aggregateStreamToLastKnown(Ride.class, UUID.randomUUID()));

            // the stream named by a declared record, in every form
            RideId rideId = new RideId(id);
            assertEquals(7, events.aggregateStream(Ride.class, rideId, 3).kilometres);
            assertEquals(7, events.aggregateStream(Ride.class, rideId, 3, NOW, null, 0).kilometres);
            assertEquals(7, events.aggregateStreamToLastKnown(Ride.class, rideId).kilometres);
            assertEquals(3, events.aggregateStreamToLastKnown(Ride.class, rideId, 2, null).kilometres);
            assertThrows(IllegalArgumentException.class, () -> events.aggregateStreamToLastKnown(Ride.class, 2));
        }
    }

    @Test
    void a_stream_named_by_a_string_is_aggregated_within_the_same_bounds() {
        String key = "ride/" + UUID.randomUUID();
        try (DocumentSession session = keyedStore.lightweightSession()) {
            session.getEvents().startStream(KeyedRide.class, key, new RideExtended(1), new RideExtended(2), new RideExtended(4));
            session.saveChanges();
        }
        try (QuerySession session = keyedStore.querySession()) {
            QueryEventStore events = session.getEvents();
            assertEquals(3, events.aggregateStream(KeyedRide.class, key, 2).kilometres);
            assertNull(events.aggregateStream(KeyedRide.class, key, 4));
            KeyedRide state = new KeyedRide();
            state.kilometres = 10;
            assertEquals(16, events.aggregateStream(KeyedRide.class, key, 0, null, state, 2).kilometres);
            assertEquals(key, state.id);
            assertEquals(7, events.aggregateStreamToLastKnown(KeyedRide.class, key).kilometres);
            assertEquals(1, events.aggregateStreamToLastKnown(KeyedRide.class, key, 1, null).kilometres);
            assertNull(events.aggregateStreamToLastKnown(KeyedRide.class, key + "/nobody"));
        }
    }

    @Test
    void an_aggregate_with_a_strong_typed_id_takes_the_streams_id_live_and_as_an_inline_snapshot() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = inlineStore.lightweightSession()) {
            session.getEvents().startStream(Parcel.class, id, new RideExtended(5), new RideExtended(6));
            session.saveChanges();
            session.getEvents().append(id, new RideExtended(7));
            session.saveChanges();
        }
        try (QuerySession session = inlineStore.querySession()) {
            // the snapshot is a document keyed by the wrapped id
            Parcel stored = session.load(Parcel.class, new ParcelId(id));
            assertEquals(new ParcelId(id), stored.id);
            assertEquals(18, stored.kilometres);
            assertEquals(3, stored.version);

            // and a live fold writes the wrapped id and the version of the last event read
            Parcel live = session.getEvents().aggregateStream(Parcel.class, id, 2);
            assertEquals(new ParcelId(id), live.id);
            assertEquals(11, live.kilometres);
            assertEquals(2, live.version);
            assertEquals(18, session.getEvents().aggregateStreamToLastKnown(Parcel.class, id).kilometres);
        }
    }

    @Test
    void an_asynchronous_projection_reads_through_the_session_and_takes_the_event_in_its_wrapper_live_and_inline() {
        UUID id = UUID.randomUUID();
        UUID lastEventId;
        try (DocumentSession session = inlineStore.lightweightSession()) {
            session.store(new RiderProfile("zoe", "Oslo"));
            session.saveChanges();
            StreamAction started = session.getEvents().startStream(RideAudit.class, id, new RideRequested("zoe"), new RideExtended(5));
            session.saveChanges();
            lastEventId = started.events().get(1).id();
        }
        try (QuerySession session = inlineStore.querySession()) {
            // inline: written by the save, by a handler that finished on another thread
            RideAudit stored = session.load(RideAudit.class, id);
            assertEquals("Oslo", stored.city);
            assertEquals(2, stored.events);
            assertEquals(lastEventId, stored.lastEventId);
            assertEquals(2L, stored.version);

            // live: the same fold, within bounds and to the last known aggregate
            RideAudit live = session.getEvents().aggregateStream(RideAudit.class, id);
            assertEquals("Oslo", live.city);
            assertEquals(lastEventId, live.lastEventId);
            // the stored event's time is cut to microseconds, as the column holds it; the save's own event still has the clock's
            assertEquals(stored.lastEventAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS), live.lastEventAt);
            assertEquals(1, session.getEvents().aggregateStream(RideAudit.class, id, 1).events);
        }
        try (DocumentSession session = inlineStore.lightweightSession()) {
            session.getEvents().append(id, new RideCancelled());
            session.saveChanges();
            assertNull(session.load(RideAudit.class, id));
            assertNull(session.getEvents().aggregateStream(RideAudit.class, id));
            assertEquals(2, session.getEvents().aggregateStreamToLastKnown(RideAudit.class, id).events);
        }
    }

    // ------------------------------------------------------------ #44: the reads

    @Test
    void a_stream_is_read_within_bounds_its_state_is_read_and_an_event_is_loaded_by_its_id() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(Ride.class, id, new RideRequested("eve"), new RideExtended(3), new RideExtended(4), new RideCancelled());
            session.saveChanges();

            // a document session reads as a query session does
            assertEquals(4L, session.getEvents().fetchStreamState(id).version());
        }

        try (QuerySession session = store.querySession()) {
            QueryEventStore events = session.getEvents();

            // up to a version: an int or a long, as Java writes it
            assertEquals(Arrays.asList(1L, 2L), versions(events.fetchStream(id, 2)));
            assertEquals(Arrays.asList(1L, 2L, 3L), versions(events.fetchStream(id, 3L)));
            // every bound, Marten's order: the version, the time, the first version; zero and null are no bound
            assertEquals(Arrays.asList(3L, 4L), versions(events.fetchStream(id, 0, null, 3)));
            assertEquals(Arrays.asList(2L, 3L), versions(events.fetchStream(id, 3, NOW, 2)));
            assertTrue(events.fetchStream(id, 0, NOW.minusMillis(1), 0).isEmpty());

            StreamState state = events.fetchStreamState(id);
            assertEquals(id, state.id());
            assertNull(state.key());
            assertEquals(4L, state.version());
            assertEquals(Ride.class, state.aggregateType());
            // the stream's own times are the server's, whatever clock stamps the events
            assertFalse(state.lastTimestamp().isBefore(state.created()));
            assertFalse(state.isArchived());
            assertEquals(0L, state.compactedVersion());
            assertNull(events.fetchStreamState(UUID.randomUUID()));

            List<EventEnvelope<?>> stream = events.fetchStream(id);
            EventEnvelope<?> untyped = events.load(stream.get(1).id());
            assertEquals(2L, untyped.version());
            assertEquals(3, ((RideExtended) untyped.data()).kilometres);

            // naming the type gives the event's data as that type
            EventEnvelope<RideExtended> typed = events.load(RideExtended.class, stream.get(2).id());
            assertEquals(4, typed.data().kilometres);
            assertEquals(id, typed.streamId());
            assertEquals("ride_called_off", events.load(RideCancelled.class, stream.get(3).id()).eventTypeName());

            assertNull(events.load(UUID.randomUUID()));
            assertNull(events.load(RideExtended.class, UUID.randomUUID()));
            assertThrows(ClassCastException.class, () -> events.load(RideRequested.class, stream.get(1).id()));
        }
    }

    @Test
    void a_stream_named_by_a_string_is_read_within_bounds_and_has_a_state() {
        String key = "ride/" + UUID.randomUUID();
        try (DocumentSession session = keyedStore.lightweightSession()) {
            session.getEvents().startStream(KeyedRide.class, key, new RideExtended(1), new RideExtended(2), new RideExtended(3));
            session.saveChanges();
        }
        try (QuerySession session = keyedStore.querySession()) {
            QueryEventStore events = session.getEvents();
            assertEquals(Arrays.asList(1L, 2L), versions(events.fetchStream(key, 2)));
            assertEquals(Arrays.asList(2L, 3L), versions(events.fetchStream(key, 0, null, 2)));
            assertEquals(Arrays.asList(2L), versions(events.fetchStream(key, 2, Instant.now().plusSeconds(60), 2)));

            StreamState state = events.fetchStreamState(key);
            assertEquals(key, state.key());
            assertNull(state.id());
            assertEquals(3L, state.version());
            assertEquals(KeyedRide.class, state.aggregateType());
            assertNull(events.fetchStreamState("nobody"));

            EventEnvelope<RideExtended> second = events.load(RideExtended.class, events.fetchStream(key).get(1).id());
            assertEquals(2, second.data().kilometres);
            assertEquals(key, second.streamKey());
        }
    }

    @Test
    void events_are_read_in_a_batch_and_by_query_plans() {
        UUID id = UUID.randomUUID();
        String key = "ride/" + UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(Ride.class, id, new RideRequested("eve"), new RideExtended(3), new RideExtended(4), new RideCancelled());
            session.saveChanges();
        }
        try (DocumentSession session = keyedStore.lightweightSession()) {
            session.getEvents().startStream(key, new RideRequested("ann"), new RideExtended(2), new RideExtended(5));
            session.saveChanges();
        }

        try (QuerySession session = store.querySession()) {
            UUID second = session.getEvents().fetchStream(id).get(1).id();

            // every event read of a batch, each overload, sent in one request
            QueryBatch batch = session.createBatchQuery();
            BatchEvents events = batch.getEvents();
            BatchResult<StreamState> state = events.fetchStreamState(id);
            BatchResult<List<EventEnvelope<?>>> whole = events.fetchStream(id);
            BatchResult<List<EventEnvelope<?>>> upTo = events.fetchStream(id, 2);
            BatchResult<List<EventEnvelope<?>>> bounded = events.fetchStream(id, 3, NOW, 2);
            BatchResult<EventEnvelope<?>> loaded = events.load(second);
            BatchResult<EventEnvelope<?>> missing = events.load(UUID.randomUUID());
            // the stream plans as items of the batch
            BatchResult<StreamState> stateByPlan = batch.queryByPlan(new FetchStreamStatePlan(id));
            BatchResult<List<EventEnvelope<?>>> byPlan = batch.queryByPlan(new FetchStreamPlan(id, 0, null, 3));
            // and a plan of the application's own, as a lambda
            BatchResult<StreamState> byLambda = batch.queryByPlan(b -> b.getEvents().fetchStreamState(id));
            assertFalse(state.isReady());
            long before = session.getRequestCount();
            batch.execute();
            assertEquals(before + 1, session.getRequestCount());

            assertEquals(4L, state.get().version());
            assertEquals(Arrays.asList(1L, 2L, 3L, 4L), versions(whole.get()));
            assertEquals(Arrays.asList(1L, 2L), versions(upTo.get()));
            assertEquals(Arrays.asList(2L, 3L), versions(bounded.get()));
            assertEquals(3, ((RideExtended) loaded.get().data()).kilometres);
            assertNull(missing.get());
            assertEquals(state.get(), stateByPlan.get());
            assertEquals(Arrays.asList(3L, 4L), versions(byPlan.get()));
            assertEquals(Ride.class, byLambda.get().aggregateType());

            // the plans alone: each constructor Java has
            assertEquals(4L, session.queryByPlan(new FetchStreamStatePlan(id)).version());
            assertEquals(4, session.queryByPlan(new FetchStreamPlan(id)).size());
            assertEquals(2, session.queryByPlan(new FetchStreamPlan(id, 2)).size());
            assertEquals(2, session.queryByPlan(new FetchStreamPlan(id, 2, NOW)).size());
            assertEquals(1, session.queryByPlan(new FetchStreamPlan(id, 2, NOW, 2)).size());
            // a plan of the application's own
            QueryPlan<Integer> kilometres = q -> q.getEvents().fetchStream(id).stream()
                .filter(e -> e.data() instanceof RideExtended).mapToInt(e -> ((RideExtended) e.data()).kilometres).sum();
            assertEquals(7, session.queryByPlan(kilometres));
        }

        try (QuerySession session = keyedStore.querySession()) {
            QueryBatch batch = session.createBatchQuery();
            BatchResult<StreamState> state = batch.getEvents().fetchStreamState(key);
            BatchResult<List<EventEnvelope<?>>> whole = batch.getEvents().fetchStream(key);
            BatchResult<List<EventEnvelope<?>>> upTo = batch.getEvents().fetchStream(key, 2);
            BatchResult<List<EventEnvelope<?>>> bounded = batch.getEvents().fetchStream(key, 3, null, 2);
            BatchResult<StreamState> stateByPlan = batch.queryByPlan(new FetchStreamStatePlan(key));
            BatchResult<List<EventEnvelope<?>>> byPlan = batch.queryByPlan(new FetchStreamPlan(key, 2));
            batch.execute();

            assertEquals(key, state.get().key());
            assertEquals(3L, state.get().version());
            assertEquals(Arrays.asList(1L, 2L, 3L), versions(whole.get()));
            assertEquals(Arrays.asList(1L, 2L), versions(upTo.get()));
            assertEquals(Arrays.asList(2L, 3L), versions(bounded.get()));
            assertEquals(3L, stateByPlan.get().version());
            assertEquals(Arrays.asList(1L, 2L), versions(byPlan.get()));

            assertEquals(3, session.queryByPlan(new FetchStreamPlan(key)).size());
            assertEquals(1, session.queryByPlan(new FetchStreamPlan(key, 0, null, 3)).size());
            assertEquals(3L, session.queryByPlan(new FetchStreamStatePlan(key)).version());
        }
    }

    @Test
    void events_are_queried_by_a_criteria_object() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_events_query cascade");
        }
        DocumentStore queried = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events_query")
            .events(events -> events
                .addEventTypes(List.of(RideRequested.class, RideExtended.class, RideCancelled.class))
                .correlationIdEnabled(true)
                .userNameEnabled(true))
            .buildStore();
        try {
            UUID one = UUID.randomUUID();
            UUID two = UUID.randomUUID();
            try (DocumentSession session = queried.lightweightSession()) {
                session.setCorrelationId("trace-1");
                session.setLastModifiedBy("ann");
                session.getEvents().startStream(one, new RideRequested("eve"), new RideExtended(3), new RideExtended(4));
                session.saveChanges();
            }
            try (DocumentSession session = queried.lightweightSession()) {
                session.setCorrelationId("trace-2");
                session.getEvents().startStream(two, new RideRequested("bob"), new RideCancelled());
                session.saveChanges();
            }

            try (QuerySession session = queried.querySession()) {
                long before = session.getRequestCount();
                PagedEvents all = session.getEvents().queryEvents(EventQuery.all());
                assertEquals(before + 1, session.getRequestCount());
                assertEquals(5L, all.totalCount());
                assertEquals(1, all.pageNumber());
                assertEquals(EventQuery.DEFAULT_PAGE_SIZE, all.pageSize());
                List<EventEnvelope<?>> events = all.events();
                assertEquals(Arrays.asList(1L, 2L, 3L, 4L, 5L), events.stream().map(EventEnvelope::sequence).collect(Collectors.toList()));

                // every member of the builder
                EventQuery everything = EventQuery.builder()
                    .eventTypeName("ride_requested")
                    .eventTypeNames("ride_extended", "ride_cancelled")
                    .streamId(one.toString())
                    .correlationId("trace-1")
                    .userName("ann")
                    .tenantId("*DEFAULT*")
                    .timestampFrom(events.get(0).timestamp())
                    .timestampTo(events.get(4).timestamp())
                    .sequenceFloor(2L)
                    .sequenceCeiling(events.get(2).sequence())
                    .pageNumber(1)
                    .pageSize(10)
                    .build();
                PagedEvents page = session.getEvents().queryEvents(everything);
                assertEquals(2L, page.totalCount());
                assertEquals(Arrays.asList(3, 4),
                    page.events().stream().map(e -> ((RideExtended) e.data()).kilometres).collect(Collectors.toList()));
                Set<EventQueryFilter> notHere = new HashSet<>(EventQueryFilter.all());
                notHere.removeAll(everything.specifiedFilters());
                // PlainJavaTagTests has the two of the tags
                assertEquals(Set.of(EventQueryFilter.CAUSATION_ID, EventQueryFilter.TAG_CONDITIONS, EventQueryFilter.TAG_VALUES), notHere);
                assertEquals(List.of("ride_requested", "ride_extended", "ride_cancelled"), everything.combinedEventTypeNames());

                // the names as a collection, and paging through a copy of a query
                EventQuery requested = EventQuery.builder().eventTypeNames(List.of("ride_requested")).pageSize(1).build();
                assertEquals("eve", ((RideRequested) session.getEvents().queryEvents(requested).events().get(0).data()).rider);
                PagedEvents second = session.getEvents().queryEvents(requested.toBuilder().pageNumber(2).build());
                assertEquals("bob", ((RideRequested) second.events().get(0).data()).rider);
                assertEquals(2L, second.totalCount());
                assertEquals(2, second.pageNumber());

                // a filter on a column the store does not write is refused by its name, with nothing sent
                long sent = session.getRequestCount();
                UnsupportedOperationException refused = assertThrows(UnsupportedOperationException.class,
                    () -> session.getEvents().queryEvents(EventQuery.builder().causationId("command-9").correlationId("trace-1").build()));
                assertTrue(refused.getMessage().contains("EventQuery.causationId"), refused.getMessage());
                assertFalse(refused.getMessage().contains("EventQuery.correlationId"), refused.getMessage());
                assertThrows(IllegalArgumentException.class, () -> session.getEvents().queryEvents(EventQuery.builder().pageSize(-1).build()));
                assertEquals(sent, session.getRequestCount());
            }

            // a document session queries too
            try (DocumentSession session = queried.lightweightSession()) {
                assertEquals(2L, session.getEvents().queryEvents(EventQuery.builder().streamId(two.toString()).build()).totalCount());
            }
        } finally {
            queried.close();
        }
    }

    // ------------------------------------------------------------ #47: one event by its id under conjoined tenancy

    /** A query session of {@code tenant}, or of the default tenant for null. */
    private static QuerySession querySessionOf(DocumentStore store, String tenant) {
        return tenant == null ? store.querySession() : store.querySession(tenant);
    }

    /** A document session of {@code tenant}, or of the default tenant for null. */
    private static DocumentSession documentSessionOf(DocumentStore store, String tenant) {
        return tenant == null ? store.lightweightSession() : store.lightweightSession(tenant);
    }

    /** The rider of the event a tenant writes; the default tenant's is "nobody". */
    private static String riderOf(String tenant) {
        return tenant == null ? "nobody" : tenant;
    }

    /** Every event of {@code eventIds} loaded by {@code session}, alone with and without its type and in one batch. */
    private static void assertLoadsItsOwnTenantsEventsOnly(QuerySession session, String reader, String[] writers, UUID[] eventIds) {
        QueryEventStore events = session.getEvents();
        for (int i = 0; i < writers.length; i++) {
            String what = "a session of the tenant " + reader + ", the event of the tenant " + writers[i];
            EventEnvelope<?> untyped = events.load(eventIds[i]);
            EventEnvelope<RideRequested> typed = events.load(RideRequested.class, eventIds[i]);
            if (Objects.equals(reader, writers[i])) {
                assertEquals(eventIds[i], untyped.id(), what);
                assertEquals(riderOf(writers[i]), typed.data().rider, what);
            } else {
                // as an id that names no event
                assertNull(untyped, what);
                assertNull(typed, what);
            }
        }

        QueryBatch batch = session.createBatchQuery();
        List<BatchResult<EventEnvelope<?>>> loaded = new ArrayList<>();
        for (UUID eventId : eventIds) loaded.add(batch.getEvents().load(eventId));
        long before = session.getRequestCount();
        batch.execute();
        assertEquals(before + 1, session.getRequestCount());
        for (int i = 0; i < writers.length; i++) {
            String what = "a batch of a session of the tenant " + reader + ", the event of the tenant " + writers[i];
            if (Objects.equals(reader, writers[i])) assertEquals(eventIds[i], loaded.get(i).get().id(), what);
            else assertNull(loaded.get(i).get(), what);
        }
    }

    @Test
    void under_conjoined_tenancy_an_event_is_loaded_by_its_id_by_a_session_of_its_tenant_only() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_events_tenancy cascade");
            statement.execute("drop schema if exists plain_java_events_tenancy_keyed cascade");
        }
        for (StreamIdentity identity : StreamIdentity.values()) {
            String schema = identity == StreamIdentity.AS_GUID ? "plain_java_events_tenancy" : "plain_java_events_tenancy_keyed";
            DocumentStore tenanted = StoreOptions.builder(dataSource())
                .databaseSchemaName(schema)
                .events(events -> events
                    .tenancyStyle(TenancyStyle.CONJOINED)
                    .streamIdentity(identity)
                    .addEventTypes(List.of(RideRequested.class, RideExtended.class)))
                .buildStore();
            try {
                // one stream id (or key) under two tenants and under the default tenant, which is a session with no tenant
                UUID stream = UUID.randomUUID();
                String[] writers = {"red", "blue", null};
                UUID[] eventIds = new UUID[writers.length];
                for (int i = 0; i < writers.length; i++) {
                    try (DocumentSession session = documentSessionOf(tenanted, writers[i])) {
                        RideRequested requested = new RideRequested(riderOf(writers[i]));
                        StreamAction start = identity == StreamIdentity.AS_GUID
                            ? session.getEvents().startStream(stream, requested, new RideExtended(i))
                            : session.getEvents().startStream("ride/" + stream, requested, new RideExtended(i));
                        session.saveChanges();
                        eventIds[i] = start.events().get(0).id();
                    }
                }

                // a session of each writer, of a tenant nobody wrote as, and of the default tenant
                for (String reader : new String[] {"red", "blue", "green", null}) {
                    try (QuerySession session = querySessionOf(tenanted, reader)) {
                        assertLoadsItsOwnTenantsEventsOnly(session, reader, writers, eventIds);
                    }
                    try (DocumentSession session = documentSessionOf(tenanted, reader)) {
                        assertLoadsItsOwnTenantsEventsOnly(session, reader, writers, eventIds);
                    }
                }
            } finally {
                tenanted.close();
            }
        }
    }

    @Test
    void an_inline_projection_keeps_its_snapshot_as_a_document_in_the_commit_of_the_events() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = inlineStore.lightweightSession()) {
            session.getEvents().startStream(RideSummary.class, id, new RideRequested("ann"), new RideExtended(5));
            session.saveChanges();
        }

        // the snapshot is a document like any other: loaded by the id of its stream, at the stream's version
        try (QuerySession session = inlineStore.querySession()) {
            RideSummary summary = session.load(RideSummary.class, id);
            assertEquals(id, summary.id);
            assertEquals("ann", summary.rider);
            assertEquals(5, summary.kilometres);
            assertEquals(2L, summary.version);
            assertEquals(2L, session.metadataFor(summary).getCurrentRevision());
        }

        try (DocumentSession session = inlineStore.lightweightSession()) {
            session.getEvents().append(id, new RideExtended(7));
            session.saveChanges();
        }
        try (QuerySession session = inlineStore.querySession()) {
            RideSummary summary = session.load(RideSummary.class, id);
            assertEquals(12, summary.kilometres);
            assertEquals(3L, summary.version);
            // and the live fold of the stream gives the same
            RideSummary live = session.getEvents().aggregateStream(RideSummary.class, id);
            assertEquals(12, live.kilometres);
            assertEquals(3L, live.version);
        }

        // the projection ends the aggregate: the document goes in the commit of that event
        try (DocumentSession session = inlineStore.lightweightSession()) {
            session.getEvents().append(id, new RideCancelled());
            session.saveChanges();
        }
        try (QuerySession session = inlineStore.querySession()) {
            assertNull(session.load(RideSummary.class, id));
            assertEquals(4, session.getEvents().fetchStream(id).size());
        }
    }

    @Test
    void a_stream_is_fetched_for_writing_and_appended_to_through_the_handle() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            EventStream<Ride> stream = session.getEvents().fetchForWriting(Ride.class, id);
            assertNull(stream.aggregate());
            assertEquals(0L, stream.startingVersion());
            assertEquals(id, stream.id());
            assertNull(stream.key());
            stream.appendOne(new RideRequested("eve"));
            stream.appendMany(new RideExtended(2), new RideExtended(3));
            stream.appendMany(List.of(new RideExtended(4)));
            assertEquals(4L, stream.currentVersion());
            assertEquals(4, stream.events().size());
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession()) {
            EventStream<Ride> stream = session.getEvents().fetchForWriting(Ride.class, id, 4L);
            assertEquals("eve", stream.aggregate().rider);
            assertEquals(9, stream.aggregate().kilometres);
            assertEquals(4L, stream.startingVersion());
            stream.appendOne(new RideExtended(1));
            session.saveChanges();

            // the version the caller expects is checked at the fetch
            ConcurrencyException stale = assertThrows(ConcurrencyException.class, () -> session.getEvents().fetchForWriting(Ride.class, id, 4L));
            assertEquals("Expected the existing version to be 4, but was 5", stale.getMessage());
        }
        try (DocumentSession session = store.lightweightSession()) {
            // the stream's row is locked until this session saves or closes
            EventStream<Ride> stream = session.getEvents().fetchForExclusiveWriting(Ride.class, id);
            assertEquals(5L, stream.startingVersion());
            stream.appendOne(new RideExtended(10));
            session.saveChanges();
        }
        try (QuerySession session = store.querySession()) {
            assertEquals(20, session.getEvents().aggregateStream(Ride.class, id).kilometres);
        }
    }

    @Test
    void a_write_behind_a_handle_fails_its_save_and_a_handle_can_ask_for_the_check_without_appending() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(Ride.class, id, new RideRequested("fay"));
            session.saveChanges();
        }
        try (DocumentSession session = store.lightweightSession(); DocumentSession other = store.lightweightSession()) {
            EventStream<Ride> stream = session.getEvents().fetchForWriting(Ride.class, id);
            stream.appendOne(new RideExtended(1));
            other.getEvents().append(id, new RideExtended(100));
            other.saveChanges();
            assertThrows(EventStreamUnexpectedMaxEventIdException.class, session::saveChanges);
        }
        try (DocumentSession session = store.lightweightSession(); DocumentSession other = store.lightweightSession()) {
            EventStream<Ride> stream = session.getEvents().fetchForWriting(Ride.class, id);
            assertFalse(stream.alwaysEnforceConsistency());
            stream.alwaysEnforceConsistency(true);
            other.getEvents().append(id, new RideExtended(100));
            other.saveChanges();
            // nothing was appended through the handle, and the save still checks the version it was fetched at
            assertThrows(EventStreamUnexpectedMaxEventIdException.class, session::saveChanges);
        }
    }

    @Test
    void a_stream_named_by_a_string_is_fetched_for_writing() {
        String key = "ride/" + UUID.randomUUID();
        try (DocumentSession session = keyedStore.lightweightSession()) {
            EventStream<KeyedRide> stream = session.getEvents().fetchForWriting(KeyedRide.class, key);
            assertNull(stream.aggregate());
            assertEquals(key, stream.key());
            assertNull(stream.id());
            stream.appendOne(new RideExtended(4));
            session.saveChanges();
        }
        try (DocumentSession session = keyedStore.lightweightSession()) {
            assertEquals(4, session.getEvents().fetchForWriting(KeyedRide.class, key, 1L).aggregate().kilometres);
            EventStream<KeyedRide> stream = session.getEvents().fetchForExclusiveWriting(KeyedRide.class, key);
            stream.appendOne(new RideExtended(6));
            session.saveChanges();
        }
        try (QuerySession session = keyedStore.querySession()) {
            assertEquals(10, session.getEvents().aggregateStream(KeyedRide.class, key).kilometres);
        }
    }

    @Test
    void an_aggregate_kept_inline_is_fetched_as_its_document_and_the_save_writes_the_snapshot() {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = inlineStore.lightweightSession()) {
            EventStream<RideSummary> stream = session.getEvents().fetchForWriting(RideSummary.class, id);
            assertNull(stream.aggregate());
            stream.appendMany(new RideRequested("gus"), new RideExtended(5));
            session.saveChanges();
        }
        try (DocumentSession session = inlineStore.lightweightSession()) {
            EventStream<RideSummary> stream = session.getEvents().fetchForWriting(RideSummary.class, id, 2L);
            assertEquals("gus", stream.aggregate().rider);
            assertEquals(2L, stream.aggregate().version);
            assertEquals(2L, stream.startingVersion());
            stream.appendOne(new RideExtended(7));
            session.saveChanges();
        }
        try (QuerySession session = inlineStore.querySession()) {
            RideSummary summary = session.load(RideSummary.class, id);
            assertEquals(12, summary.kilometres);
            assertEquals(3L, summary.version);
        }
    }

    // ------------------------------------------------------------ #43: metadata, event type names and the indexes

    /** A family of events under a sealed interface: registering the interface registers what it permits. */
    public sealed interface FareEvent permits FareQuoted, FareWaived {}

    public record FareQuoted(int cents) implements FareEvent {}

    public record FareWaived(String reason) implements FareEvent {}

    /** Two events of one simple name in two classes: the smarter naming style tells them apart. */
    public static class Pickups {
        public record Changed(String corner) {}
    }

    public static class Dropoffs {
        public record Changed(String corner) {}
    }

    @Test
    void metadata_event_type_names_and_indexes_are_set_through_the_builder_and_an_event_carries_its_own_metadata() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_events_options cascade");
        }
        DocumentStore configured = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events_options")
            .events(events -> events
                .namingStyle(EventNamingStyle.SMARTER_TYPE_NAME)
                .addEventType(FareEvent.class)
                .addEventTypes(List.of(Pickups.Changed.class, Dropoffs.Changed.class))
                .mapEventTypeWithNameSuffix(RideExtended.class, "legacy")
                .mapEventTypeWithNameSuffix(RideCancelled.class, "ride_called_off", "eu")
                .mapEventTypeWithSchemaVersion(RideRequested.class, 2)
                .mapEventTypeWithSchemaVersion(RideReassigned.class, "driver_changed", 3)
                .correlationIdEnabled(true)
                .causationIdEnabled(true)
                .headersEnabled(true)
                .userNameEnabled(true)
                .enableUniqueIndexOnEventId(true)
                .enableEventTypeIndex(true)
                .ignoreIndex("idx_made_by_the_dba"))
            .buildStore();
        try {
            assertEquals(EventNamingStyle.SMARTER_TYPE_NAME, configured.getOptions().getEvents().getNamingStyle());
            assertEquals(List.of("idx_made_by_the_dba"), configured.getOptions().getEvents().getIgnoredIndexes());
            assertTrue(configured.getOptions().getEvents().getMetadata().getHeadersEnabled());

            UUID id = UUID.randomUUID();
            UUID ownId = UUID.randomUUID();
            Instant ownTime = Instant.parse("2031-01-02T03:04:05.678901Z");
            try (DocumentSession session = configured.lightweightSession()) {
                session.setCorrelationId("trace-1");
                session.setCausationId("command-9");
                session.setLastModifiedBy("ann");
                session.setHeader("region", "eu");
                // an event wrapped by the application carries its own id, time and metadata
                Event<?> quoted = session.getEvents().buildEvent(new FareQuoted(1250))
                    .id(ownId).atTimestamp(ownTime).correlationId("trace-own").withHeader("fare", "night");
                session.getEvents().startStream(id, new RideRequested("ann"), quoted, new FareWaived("delay"),
                    new Pickups.Changed("5th"), new Dropoffs.Changed("9th"), new RideExtended(3), new RideCancelled(), new RideReassigned(ownId));
                session.saveChanges();
            }
            try (QuerySession session = configured.querySession()) {
                List<EventEnvelope<?>> events = session.getEvents().fetchStream(id);
                assertEquals(
                    List.of("ride_requested_v2", "plain_java_event_tests.fare_quoted", "plain_java_event_tests.fare_waived",
                        "pickups.changed", "dropoffs.changed", "ride_extended_legacy", "ride_called_off_eu", "driver_changed_v3"),
                    events.stream().map(EventEnvelope::eventTypeName).collect(Collectors.toList()));

                EventEnvelope<?> first = events.get(0);
                assertEquals("trace-1", first.correlationId());
                assertEquals("command-9", first.causationId());
                assertEquals("ann", first.userName());
                assertEquals("eu", first.header("region"));
                assertEquals(NOW.getClass(), first.timestamp().getClass());

                EventEnvelope<?> own = events.get(1);
                assertEquals(ownId, own.id());
                assertEquals(ownTime, own.timestamp());
                assertEquals("trace-own", own.correlationId());
                assertEquals("command-9", own.causationId());
                assertEquals("night", own.header("fare"));
                assertEquals("eu", own.header("region"));
                assertEquals(new FareQuoted(1250), own.data());
                assertEquals(new FareWaived("delay"), events.get(2).data());
                assertEquals(new Pickups.Changed("5th"), events.get(3).data());
                assertEquals(new Dropoffs.Changed("9th"), events.get(4).data());
                assertEquals(new RideReassigned(ownId), events.get(7).data());
            }
            // the unique index on the event id refuses a second event of the id
            try (DocumentSession session = configured.lightweightSession()) {
                session.getEvents().startStream(UUID.randomUUID(), session.getEvents().buildEvent(new RideExtended(1)).id(ownId));
                assertThrows(RuntimeException.class, session::saveChanges);
            }
        } finally {
            configured.close();
        }
    }

    // ------------------------------------------------------------ #43: tombstones

    /** A document stored beside the events: inserting its id again fails a save on reading the insert's answer. */
    public static class RideNote {
        public UUID id = UUID.randomUUID();
    }

    /** What a Java observer is told about the sequences of failed saves. */
    public static class SequenceObserver implements StoreObserver {
        final List<String> told = new CopyOnWriteArrayList<>();

        @Override
        public void tombstoneWriteFailed(int tombstones, Throwable failure) {
            told.add("tombstones not written: " + tombstones);
        }

        @Override
        public void eventSequencesUnfilled(int events, String sqlState) {
            told.add("unfilled: " + events + " " + sqlState);
        }
    }

    @Test
    void a_failed_save_leaves_tombstones_that_are_written_before_close_returns_and_read_as_tombstones() throws SQLException {
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_events_tombstones cascade");
        }
        SequenceObserver observer = new SequenceObserver();
        DocumentStore failing = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events_tombstones")
            .observer(observer)
            .buildStore();
        UUID id = UUID.randomUUID();
        RideNote note = new RideNote();
        try (DocumentSession session = failing.lightweightSession()) {
            session.getEvents().startStream(id, new RideRequested("ann"));
            session.store(note);
            session.saveChanges();
        }
        try (DocumentSession session = failing.lightweightSession()) {
            // the store refuses this save on reading the insert's answer, behind the append's: it knows the sequences
            StreamAction action = session.getEvents().append(id, new RideExtended(1), new RideExtended(2));
            RideNote again = new RideNote();
            again.id = note.id;
            session.insert(again);
            assertThrows(RuntimeException.class, session::saveChanges);
            assertEquals(Arrays.asList(2L, 3L), action.events().stream().map(EventEnvelope::sequence).collect(Collectors.toList()));
        }
        try (DocumentSession session = failing.lightweightSession()) {
            // the server refuses this one behind the append, whose answer is kept: its number is filled too
            StreamAction action = session.getEvents().append(id, new RideExtended(3));
            session.queueSqlCommand("select 1 / 0");
            assertThrows(RuntimeException.class, session::saveChanges);
            assertEquals(List.of(4L), action.events().stream().map(EventEnvelope::sequence).collect(Collectors.toList()));
        }
        // the close waits for the tombstones of both failed saves
        failing.close();
        assertEquals(List.of(), observer.told);

        UUID tombstoneStream;
        try (Connection conn = dataSource().getConnection();
             PreparedStatement statement = conn.prepareStatement(
                 "select stream_id, type, mt_dotnet_type, version from plain_java_events_tombstones.mt_events where seq_id = ?")) {
            statement.setLong(1, 2L);
            try (ResultSet row = statement.executeQuery()) {
                assertTrue(row.next(), "the tombstone is stored once the store is closed");
                tombstoneStream = row.getObject(1, UUID.class);
                assertEquals(Tombstone.NAME, row.getString(2));
                assertEquals(Tombstone.DOTNET_TYPE_NAME, row.getString(3));
                assertEquals(2L, row.getLong(4));
            }
        }

        // a store that never wrote a tombstone reads them as tombstones, and the stream is where it was
        DocumentStore reading = StoreOptions.builder(dataSource()).databaseSchemaName("plain_java_events_tombstones").buildStore();
        try (QuerySession session = reading.querySession()) {
            List<EventEnvelope<?>> tombstones = session.getEvents().fetchStream(tombstoneStream);
            assertEquals(Arrays.asList(2L, 3L, 4L), tombstones.stream().map(EventEnvelope::sequence).collect(Collectors.toList()));
            for (EventEnvelope<?> tombstone : tombstones) assertEquals(new Tombstone(), tombstone.data());
            assertEquals(Arrays.asList(1L), versions(session.getEvents().fetchStream(id)));
        } finally {
            reading.close();
        }
    }
}
