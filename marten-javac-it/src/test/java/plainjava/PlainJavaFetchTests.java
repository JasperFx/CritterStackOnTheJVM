package plainjava;

import net.jasperfx.ConcurrencyException;
import net.jasperfx.events.EventAppendMode;
import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventStream;
import net.jasperfx.events.StreamIdentity;
import net.jasperfx.events.StubEventStream;
import net.jasperfx.events.TenancyStyle;
import net.jasperfx.events.fetching.AggregateCacheKey;
import net.jasperfx.events.fetching.AggregateWriteCache;
import net.jasperfx.events.fetching.CachedAggregate;
import net.jasperfx.events.fetching.RecentlyUsedAggregateWriteCache;
import net.jasperfx.marten.BatchResult;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.QueryBatch;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.marten.events.InvalidStreamOperationException;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.SingleStreamProjection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import plainjava.PlainJavaEventTests.KeyedRide;
import plainjava.PlainJavaEventTests.KeyedRideProjection;
import plainjava.PlainJavaEventTests.Parcel;
import plainjava.PlainJavaEventTests.ParcelId;
import plainjava.PlainJavaEventTests.ParcelProjection;
import plainjava.PlainJavaEventTests.Ride;
import plainjava.PlainJavaEventTests.RideExtended;
import plainjava.PlainJavaEventTests.RideProjection;
import plainjava.PlainJavaEventTests.RideRequested;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #48, the Java path: plain Java (javac, no Kotlin compiler and no annotation processor) fetches the latest
 * aggregate, projects it with what the session has pending, writes to an aggregate with a lambda, fetches several
 * streams at once and in a batch, names a stream by the aggregate's own id type, turns the aggregates' identity map
 * off, keeps aggregates in the write cache (the store's and one written in Java), and tests a handler with a
 * {@link StubEventStream} and no store.
 */
class PlainJavaFetchTests {
    private static DocumentStore store;
    private static DocumentStore keyedStore;
    private static DocumentStore quickStore;

    /** An aggregate that copies the metadata of the last event it applied. */
    public static class RideLog {
        public UUID id;
        public long version;
        public long lastEventVersion;
        public Instant lastEventAt;
        public String lastUser;
    }

    public static class RideLogProjection extends SingleStreamProjection<RideLog, UUID, Object> {
        @Override
        public RideLog evolve(RideLog snapshot, UUID id, EventEnvelope<?> event) {
            RideLog log = snapshot == null ? new RideLog() : snapshot;
            log.lastEventVersion = event.version();
            log.lastEventAt = event.timestamp();
            log.lastUser = event.userName();
            return log;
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
            statement.execute("drop schema if exists plain_java_fetches cascade");
            statement.execute("drop schema if exists plain_java_fetches_keyed cascade");
            statement.execute("drop schema if exists plain_java_fetches_quick cascade");
        }
        store = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_fetches")
            .events(events -> events.userNameEnabled(true))
            .projections(projections -> projections
                .add(new RideProjection(), ProjectionLifecycle.LIVE)
                .add(new ParcelProjection(), ProjectionLifecycle.INLINE)
                .add(new RideLogProjection(), ProjectionLifecycle.INLINE))
            .buildStore();
        keyedStore = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_fetches_keyed")
            .events(events -> events.streamIdentity(StreamIdentity.AS_STRING))
            .projections(projections -> projections.add(KeyedRide.class, new KeyedRideProjection(), ProjectionLifecycle.LIVE))
            .buildStore();
        quickStore = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_fetches_quick")
            .events(events -> events.appendMode(EventAppendMode.QUICK).useIdentityMapForAggregates(false))
            .projections(projections -> projections.add(new RideProjection(), ProjectionLifecycle.LIVE))
            .buildStore();
    }

    @AfterAll
    static void closeTheStores() {
        store.close();
        keyedStore.close();
        quickStore.close();
    }

    private static UUID ride(DocumentStore store, int kilometres) {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(Ride.class, id, new RideRequested("ann"), new RideExtended(kilometres));
            session.saveChanges();
        }
        return id;
    }

    @Test
    void the_latest_aggregate_with_and_without_what_is_pending() {
        UUID id = ride(store, 5);
        try (DocumentSession session = store.lightweightSession()) {
            assertEquals(5, session.getEvents().fetchLatest(Ride.class, id).kilometres);
            assertNull(session.getEvents().fetchLatest(Ride.class, UUID.randomUUID()));

            session.getEvents().append(id, new RideExtended(3));
            assertEquals(5, session.getEvents().fetchLatest(Ride.class, id).kilometres);
            assertEquals(8, session.getEvents().projectLatest(Ride.class, id).kilometres);
            session.saveChanges();
            assertEquals(8, session.getEvents().fetchLatest(Ride.class, id).kilometres);
        }
    }

    @Test
    void the_aggregate_the_next_save_writes() {
        UUID id = ride(store, 5);
        try (DocumentSession session = store.lightweightSession()) {
            session.setLastModifiedBy("bea");
            session.getEvents().fetchForWriting(RideLog.class, id).appendOne(new RideExtended(1));
            RideLog log = session.getEvents().projectLatestForCommit(RideLog.class, id);
            assertEquals(3L, log.lastEventVersion);
            assertEquals("bea", log.lastUser);
            session.saveChanges();

            try (DocumentSession other = store.lightweightSession()) {
                RideLog stored = other.getEvents().fetchLatest(RideLog.class, id);
                assertEquals(log.lastEventAt, stored.lastEventAt);
                assertEquals(3L, stored.version);
            }
        }
        // a plain append has no version before its save
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().append(id, new RideExtended(1));
            assertThrows(IllegalStateException.class, () -> session.getEvents().projectLatestForCommit(RideLog.class, id));
        }
        // a version changed after the call would make its answer wrong, so the save says so
        try (DocumentSession session = store.lightweightSession(); DocumentSession other = store.lightweightSession()) {
            session.getEvents().fetchForWriting(Ride.class, id).appendOne(new RideExtended(1));
            session.getEvents().projectLatestForCommit(Ride.class, id);
            other.getEvents().append(id, new RideExtended(1));
            other.saveChanges();
            session.getEvents().fetchForWriting(Ride.class, id);
            assertThrows(InvalidStreamOperationException.class, session::saveChanges);
        }
    }

    @Test
    void writing_to_an_aggregate_with_a_lambda() {
        for (DocumentStore each : List.of(store, quickStore)) {
            UUID id = ride(each, 5);
            try (DocumentSession session = each.lightweightSession()) {
                session.getEvents().writeToAggregate(Ride.class, id, stream -> stream.appendOne(new RideExtended(stream.aggregate().kilometres)));
                session.getEvents().writeToAggregate(Ride.class, id, 3, stream -> stream.appendOne(new RideExtended(1)));
                session.getEvents().writeExclusivelyToAggregate(Ride.class, id, stream -> stream.appendOne(new RideExtended(1)));
                assertThrows(ConcurrencyException.class,
                    () -> session.getEvents().writeToAggregate(Ride.class, id, 2, stream -> stream.appendOne(new RideExtended(1))));
            }
            try (DocumentSession session = each.lightweightSession()) {
                assertEquals(12, session.getEvents().fetchLatest(Ride.class, id).kilometres);
            }
        }
    }

    @Test
    void several_streams_at_once() {
        UUID first = ride(store, 5);
        UUID second = ride(store, 9);
        try (DocumentSession session = store.lightweightSession()) {
            List<EventStream<Ride>> rides = session.getEvents().fetchManyForWriting(Ride.class, List.of(second, first));
            assertEquals(List.of(9, 5), rides.stream().map(ride -> ride.aggregate().kilometres).toList());
            for (EventStream<Ride> ride : rides) ride.appendOne(new RideExtended(1));
            session.saveChanges();
            assertThrows(IllegalArgumentException.class, () -> session.getEvents().fetchManyForWriting(Ride.class, List.of(first, first)));
        }
        try (DocumentSession session = store.lightweightSession()) {
            assertEquals(6, session.getEvents().fetchLatest(Ride.class, first).kilometres);
        }
    }

    @Test
    void the_fetches_in_a_batch() {
        UUID first = ride(store, 5);
        UUID second = ride(store, 9);
        UUID third = ride(store, 2);
        try (DocumentSession session = store.lightweightSession()) {
            QueryBatch batch = session.createBatchQuery();
            BatchResult<EventStream<Ride>> writing = batch.getEvents().fetchForWriting(Ride.class, first);
            BatchResult<EventStream<Ride>> expecting = batch.getEvents().fetchForWriting(Ride.class, second, 2);
            BatchResult<EventStream<RideLog>> locked = batch.getEvents().fetchForExclusiveWriting(RideLog.class, third);
            BatchResult<Ride> latest = batch.getEvents().fetchLatest(Ride.class, second);
            batch.execute();

            assertEquals(5, writing.get().aggregate().kilometres);
            assertEquals(2L, expecting.get().startingVersion());
            assertNotNull(locked.get().aggregate());
            assertEquals(9, latest.get().kilometres);
            writing.get().appendOne(new RideExtended(1));
            session.saveChanges();
        }
        try (DocumentSession session = keyedStore.lightweightSession()) {
            QueryBatch batch = session.createBatchQuery();
            BatchResult<EventStream<KeyedRide>> missing = batch.getEvents().fetchForWriting(KeyedRide.class, "ride/none");
            BatchResult<KeyedRide> latest = batch.getEvents().fetchLatest(KeyedRide.class, "ride/none");
            batch.execute();
            assertNull(missing.get().aggregate());
            assertNull(latest.get());
        }
    }

    @Test
    void a_stream_named_by_a_key() {
        String key = "ride/" + UUID.randomUUID();
        try (DocumentSession session = keyedStore.lightweightSession()) {
            session.getEvents().writeToAggregate(KeyedRide.class, key, stream -> stream.appendOne(new RideExtended(4)));
            session.getEvents().append(key, new RideExtended(2));
            assertEquals(6, session.getEvents().projectLatest(KeyedRide.class, key).kilometres);
            session.saveChanges();
            assertEquals(6, session.getEvents().fetchManyForWriting(KeyedRide.class, List.of(key)).get(0).aggregate().kilometres);
        }
    }

    @Test
    void a_stream_named_by_the_aggregates_own_id_type() {
        ParcelId id = new ParcelId(UUID.randomUUID());
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().fetchForWriting(Parcel.class, id).appendOne(new RideExtended(4));
            assertEquals(4, session.getEvents().projectLatestForCommit(Parcel.class, id).kilometres);
            session.saveChanges();
            session.getEvents().writeToAggregate(Parcel.class, id, 1, stream -> stream.appendOne(new RideExtended(1)));
            session.getEvents().writeExclusivelyToAggregate(Parcel.class, id, stream -> stream.appendOne(new RideExtended(1)));
        }
        try (DocumentSession session = store.lightweightSession()) {
            Parcel latest = session.getEvents().fetchLatest(Parcel.class, id);
            assertEquals(6, latest.kilometres);
            assertEquals(id, latest.id);
            assertEquals(3, session.getEvents().fetchForWriting(Parcel.class, id, 3).currentVersion());
            assertEquals(1, session.getEvents().fetchManyForWriting(Parcel.class, List.of(id)).size());
            assertThrows(IllegalArgumentException.class, () -> session.getEvents().fetchLatest(Parcel.class, new RideExtended(1)));
        }
    }

    /** The write cache: the default one with a limit, and one of the application's own, as a decorator is written. */
    @Test
    void aggregates_cached_between_sessions() {
        CountingCache cache = new CountingCache();
        try (DocumentStore cached = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_fetches")
            .events(events -> events.userNameEnabled(true)
                .cacheAggregatesForWriting(Ride.class)
                .cacheAggregatesForWriting(Parcel.class, 50)
                .aggregateWriteCache(cache))
            .projections(projections -> projections
                .add(new RideProjection(), ProjectionLifecycle.LIVE)
                .add(new ParcelProjection(), ProjectionLifecycle.INLINE)
                .add(new RideLogProjection(), ProjectionLifecycle.INLINE))
            .buildStore()) {
            UUID ride = ride(cached, 5);
            ParcelId parcel = new ParcelId(UUID.randomUUID());
            for (int round = 0; round < 3; round++) {
                try (DocumentSession session = cached.lightweightSession()) {
                    EventStream<Ride> stream = session.getEvents().fetchForWriting(Ride.class, ride);
                    assertEquals(5 + round, stream.aggregate().kilometres);
                    stream.appendOne(new RideExtended(1));
                    EventStream<Parcel> other = session.getEvents().fetchForWriting(Parcel.class, parcel);
                    assertEquals(round, other.aggregate() == null ? 0 : other.aggregate().kilometres);
                    if (round > 0) assertEquals(parcel, other.aggregate().id);
                    other.appendOne(new RideExtended(1));
                    session.saveChanges();
                }
            }
            // the first fetch of each finds nothing, and a parcel that is not stored yet leaves nothing behind
            assertEquals(3, cache.hits);
        }
        assertThrows(IllegalArgumentException.class, () -> new RecentlyUsedAggregateWriteCache(0));
    }

    static class CountingCache implements AggregateWriteCache {
        private final RecentlyUsedAggregateWriteCache entries = new RecentlyUsedAggregateWriteCache(10);
        int hits;

        @Override
        public CachedAggregate take(AggregateCacheKey key) {
            CachedAggregate entry = entries.take(key);
            if (entry != null) hits++;
            return entry;
        }

        @Override
        public void store(AggregateCacheKey key, Object aggregate, long version) { entries.store(key, aggregate, version); }

        @Override
        public void evict(AggregateCacheKey key) { entries.evict(key); }
    }

    /** A handler as an application writes one: it is handed the stream, and decides. */
    static void extend(int kilometres, EventStream<Ride> stream) {
        Ride ride = stream.aggregate();
        if (ride == null) stream.appendOne(new RideRequested("walk-in"));
        else if (ride.kilometres + kilometres <= 100) stream.appendOne(new RideExtended(kilometres));
    }

    @Test
    void a_handler_is_tested_with_no_store() {
        Ride ride = new Ride();
        ride.kilometres = 95;
        StubEventStream<Ride> stream = new StubEventStream<>(ride);
        extend(10, stream);
        assertTrue(stream.eventsAppended().isEmpty());
        extend(5, stream);
        assertEquals(5, ((RideExtended) stream.eventsAppended().get(0)).kilometres);

        StubEventStream<Ride> missing = new StubEventStream<>(null);
        extend(5, missing);
        assertTrue(missing.eventsAppended().get(0) instanceof RideRequested);
    }

    /**
     * #49: one stream id used by two tenants, from the session of a tenant and from a session nested with
     * {@code forTenant}: appended to, fetched for writing, exclusively too, read and aggregated, with one save.
     */
    @Test
    void the_streams_of_two_tenants_under_one_id() throws SQLException {
        String[] schemas = {"plain_java_tenants", "plain_java_tenants_keyed"};
        try (Connection conn = dataSource().getConnection(); Statement statement = conn.createStatement()) {
            statement.execute("drop schema if exists plain_java_tenants cascade");
            statement.execute("drop schema if exists plain_java_tenants_keyed cascade");
        }
        for (StreamIdentity identity : StreamIdentity.values()) {
            boolean keyed = identity == StreamIdentity.AS_STRING;
            Class<?> type = keyed ? KeyedRide.class : Ride.class;
            Object id = keyed ? "ride-1" : UUID.randomUUID();
            try (DocumentStore tenanted = StoreOptions.builder(dataSource())
                .databaseSchemaName(schemas[identity.ordinal()])
                .events(events -> events.streamIdentity(identity).tenancyStyle(TenancyStyle.CONJOINED))
                .allDocumentsAreMultiTenanted()
                .projections(projections -> {
                    if (keyed) projections.add(KeyedRide.class, new KeyedRideProjection(), ProjectionLifecycle.INLINE);
                    else projections.add(new RideProjection(), ProjectionLifecycle.INLINE);
                })
                .buildStore()) {

                try (DocumentSession session = tenanted.lightweightSession("red")) {
                    for (String tenant : List.of("red", "blue")) {
                        DocumentSession nested = session.forTenant(tenant);
                        if (keyed) nested.getEvents().startStream((String) id, new RideRequested(tenant));
                        else nested.getEvents().startStream((UUID) id, new RideRequested(tenant));
                    }
                    session.saveChanges();

                    session.getEvents().fetchForWriting(type, id).appendOne(new RideExtended(3));
                    session.forTenant("blue").getEvents().fetchForExclusiveWriting(type, id).appendMany(new RideExtended(4), new RideExtended(5));
                    session.saveChanges();
                    assertEquals(3, kilometres(session.getEvents().fetchLatest(type, id)));
                    assertEquals(9, kilometres(session.forTenant("blue").getEvents().fetchLatest(type, id)));
                }

                try (DocumentSession blue = tenanted.lightweightSession("blue"); DocumentSession nobody = tenanted.lightweightSession()) {
                    assertEquals(3, blue.getEvents().fetchStream(id).size());
                    assertEquals("blue", blue.getEvents().fetchStream(id).get(0).tenantId());
                    assertEquals(3, blue.getEvents().fetchStreamState(id).version());
                    assertEquals(9, kilometres(blue.getEvents().aggregateStream(type, id)));
                    assertEquals(9, kilometres(blue.load(type, id)));
                    assertNull(nobody.getEvents().fetchStreamState(id), "the default tenant has no such stream");
                    assertNull(nobody.load(type, id));
                }
            }
        }
    }

    private static int kilometres(Object ride) {
        return ride instanceof KeyedRide keyed ? keyed.kilometres : ((Ride) ride).kilometres;
    }
}
