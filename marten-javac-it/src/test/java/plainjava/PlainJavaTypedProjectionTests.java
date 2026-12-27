package plainjava;

import net.jasperfx.events.EventEnvelope;
import net.jasperfx.events.EventStream;
import net.jasperfx.marten.DocumentSession;
import net.jasperfx.marten.DocumentStore;
import net.jasperfx.marten.StoreOptions;
import net.jasperfx.projections.ProjectionLifecycle;
import net.jasperfx.projections.ProjectionSession;
import net.jasperfx.projections.SingleStreamProjection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * #55, the Java path: a projection whose third type argument is a sealed interface, over streams that also hold an
 * event outside it. {@code event.data()} is a {@link VoyageEvent} without a cast, so a {@code switch} over it is
 * exhaustive, and an event that is none is never handed over.
 */
class PlainJavaTypedProjectionTests {
    public sealed interface VoyageEvent permits Sailed, Docked {}
    public record Sailed(String port) implements VoyageEvent {}
    public record Docked(String port, int miles) implements VoyageEvent {}
    /** Not a {@link VoyageEvent}. */
    public record Remarked(String text) {}

    /** One aggregate type for each projection, so that one store holds all four. */
    public abstract static class Voyage {
        public UUID id;
        public long version;
        public String port;
        public int miles;
        public int applied;
    }
    public static class LiveVoyage extends Voyage {}
    public static class LiveAsyncVoyage extends Voyage {}
    public static class InlineVoyage extends Voyage {}
    public static class InlineAsyncVoyage extends Voyage {}

    private static <V extends Voyage> V sail(V voyage, VoyageEvent event) {
        voyage.applied++;
        switch (event) {
            case Sailed sailed -> voyage.port = sailed.port();
            case Docked docked -> {
                voyage.port = docked.port();
                voyage.miles += docked.miles();
            }
        }
        return voyage;
    }

    public static class LiveVoyageProjection extends SingleStreamProjection<LiveVoyage, UUID, VoyageEvent> {
        @Override
        public LiveVoyage evolve(LiveVoyage snapshot, UUID id, EventEnvelope<? extends VoyageEvent> event) {
            return sail(snapshot == null ? new LiveVoyage() : snapshot, event.data());
        }
    }

    public static class InlineVoyageProjection extends SingleStreamProjection<InlineVoyage, UUID, VoyageEvent> {
        @Override
        public InlineVoyage evolve(InlineVoyage snapshot, UUID id, EventEnvelope<? extends VoyageEvent> event) {
            return sail(snapshot == null ? new InlineVoyage() : snapshot, event.data());
        }
    }

    public static class LiveAsyncVoyageProjection extends SingleStreamProjection<LiveAsyncVoyage, UUID, VoyageEvent> {
        @Override
        public CompletionStage<LiveAsyncVoyage> evolveAsync(
                LiveAsyncVoyage snapshot, UUID id, ProjectionSession session, EventEnvelope<? extends VoyageEvent> event) {
            VoyageEvent data = event.data();
            return CompletableFuture.supplyAsync(() -> sail(snapshot == null ? new LiveAsyncVoyage() : snapshot, data));
        }
    }

    public static class InlineAsyncVoyageProjection extends SingleStreamProjection<InlineAsyncVoyage, UUID, VoyageEvent> {
        @Override
        public CompletionStage<InlineAsyncVoyage> evolveAsync(
                InlineAsyncVoyage snapshot, UUID id, ProjectionSession session, EventEnvelope<? extends VoyageEvent> event) {
            return CompletableFuture.completedFuture(sail(snapshot == null ? new InlineAsyncVoyage() : snapshot, event.data()));
        }
    }

    /** Where the event that is not a {@link VoyageEvent} stands. */
    enum Foreign {
        FIRST(new Remarked("packed"), new Sailed("Oslo"), new Docked("Bergen", 300)),
        MIDDLE(new Sailed("Oslo"), new Remarked("fog"), new Docked("Bergen", 300)),
        LAST(new Sailed("Oslo"), new Docked("Bergen", 300), new Remarked("moored"));

        final List<Object> events;

        Foreign(Object... events) {
            this.events = List.of(events);
        }
    }

    private static DocumentStore live;
    private static DocumentStore inline;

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
            statement.execute("drop schema if exists plain_java_typed_live cascade");
            statement.execute("drop schema if exists plain_java_typed_inline cascade");
        }
        live = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_typed_live")
            .projections(projections -> projections
                .add(new LiveVoyageProjection(), ProjectionLifecycle.LIVE)
                .add(new LiveAsyncVoyageProjection(), ProjectionLifecycle.LIVE))
            .buildStore();
        inline = StoreOptions.builder(dataSource())
            .databaseSchemaName("plain_java_typed_inline")
            .projections(projections -> projections
                .add(new InlineVoyageProjection(), ProjectionLifecycle.INLINE)
                .add(new InlineAsyncVoyageProjection(), ProjectionLifecycle.INLINE))
            .buildStore();
    }

    @AfterAll
    static void closeTheStores() {
        live.close();
        inline.close();
    }

    private static UUID start(DocumentStore store, Foreign foreign) {
        UUID id = UUID.randomUUID();
        try (DocumentSession session = store.lightweightSession()) {
            session.getEvents().startStream(id, foreign.events);
            session.saveChanges();
        }
        return id;
    }

    private static void assertVoyage(Voyage voyage) {
        assertEquals("Bergen", voyage.port);
        assertEquals(300, voyage.miles);
        assertEquals(2, voyage.applied);
        assertEquals(3L, voyage.version);
    }

    @ParameterizedTest
    @EnumSource(Foreign.class)
    void aggregated_live(Foreign foreign) {
        UUID id = start(live, foreign);
        try (DocumentSession session = live.lightweightSession()) {
            assertVoyage(session.getEvents().aggregateStream(LiveVoyage.class, id));
        }
    }

    @ParameterizedTest
    @EnumSource(Foreign.class)
    void aggregated_live_by_an_asynchronous_projection(Foreign foreign) {
        UUID id = start(live, foreign);
        try (DocumentSession session = live.lightweightSession()) {
            assertVoyage(session.getEvents().aggregateStream(LiveAsyncVoyage.class, id));
        }
    }

    @ParameterizedTest
    @EnumSource(Foreign.class)
    void fetched_for_writing(Foreign foreign) {
        UUID id = start(live, foreign);
        try (DocumentSession session = live.lightweightSession()) {
            EventStream<LiveVoyage> stream = session.getEvents().fetchForWriting(LiveVoyage.class, id);
            assertVoyage(stream.aggregate());
            assertEquals(3L, stream.currentVersion());
            assertVoyage(session.getEvents().fetchForWriting(LiveAsyncVoyage.class, id).aggregate());
        }
    }

    @ParameterizedTest
    @EnumSource(Foreign.class)
    void kept_inline(Foreign foreign) {
        UUID id = start(inline, foreign);
        try (DocumentSession session = inline.lightweightSession()) {
            assertVoyage(session.load(InlineVoyage.class, id));
            assertVoyage(session.load(InlineAsyncVoyage.class, id));
            session.getEvents().append(id, new Remarked("one more"), new Docked("Tromso", 700));
            session.saveChanges();
            InlineVoyage voyage = session.load(InlineVoyage.class, id);
            assertEquals(1000, voyage.miles);
            assertEquals(5L, voyage.version);
        }
    }
}
