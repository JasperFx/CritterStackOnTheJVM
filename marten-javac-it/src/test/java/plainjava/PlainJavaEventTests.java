package plainjava;

import net.jasperfx.events.EmptyEventStreamException;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.ExistingStreamIdCollisionException;
import net.jasperfx.events.StreamAction;
import net.jasperfx.events.StreamIdentity;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QuerySession;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.events.EventStoreOperations;
import net.jasperfx.marten.events.QueryEventStore;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.SingleStreamProjection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #8, the Java path: plain Java (javac, no Kotlin compiler and no annotation processor) starts streams, appends to
 * them, reads them and aggregates them live through {@code session.getEvents()}. Every call that takes events is an
 * overload Java can call, with the events one by one or as a collection, and the aggregate is built by an explicit
 * {@code evolve}: the path every language has.
 */
class PlainJavaEventTests {
    private static final Instant NOW = Instant.parse("2026-05-06T07:08:09.123456Z");
    private static DocumentStore store;
    private static DocumentStore keyedStore;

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
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events")
            .events(events -> events
                .addEventType(RideRequested.class)
                .addEventTypes(List.of(RideExtended.class, RideCancelled.class))
                .mapEventType(RideCancelled.class, "ride_called_off")
                .clock(Clock.fixed(NOW, ZoneOffset.UTC)))
            .projections(projections -> projections.add(new RideProjection(), ProjectionLifecycle.LIVE))
            .buildStore();
        keyedStore = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_events_keyed")
            .events(events -> events.streamIdentity(StreamIdentity.AS_STRING))
            .projections(projections -> projections.add(KeyedRide.class, new KeyedRideProjection(), ProjectionLifecycle.LIVE))
            .buildStore();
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
}
