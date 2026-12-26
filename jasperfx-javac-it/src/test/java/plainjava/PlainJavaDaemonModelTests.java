package plainjava;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import net.jasperfx.events.EventDatabase;
import net.jasperfx.events.EventRegistry;
import net.jasperfx.events.daemon.DaemonMode;
import net.jasperfx.events.daemon.DaemonSettings;
import net.jasperfx.events.daemon.ErrorHandlingOptions;
import net.jasperfx.events.daemon.ProgressionConflicts;
import net.jasperfx.events.daemon.ProjectionErrorAction;
import net.jasperfx.events.daemon.ProjectionLockIds;
import net.jasperfx.events.daemon.ShardExecutionMode;
import net.jasperfx.events.daemon.ShardFailure;
import net.jasperfx.events.daemon.TransientFailures;
import net.jasperfx.events.daemon.highwater.HighWaterDetector;
import net.jasperfx.events.daemon.highwater.HighWaterStatistics;
import net.jasperfx.events.upcasting.JsonEventUpcaster;
import net.jasperfx.events.upcasting.TypedEventUpcaster;
import net.jasperfx.events.upcasting.UpcastPayload;
import net.jasperfx.projections.AsyncOptions;
import net.jasperfx.projections.EventPage;
import net.jasperfx.projections.ProjectionExceptions;
import net.jasperfx.projections.ShardName;
import net.jasperfx.projections.ShardState;
import org.junit.jupiter.api.Test;

/**
 * Issue #29: the daemon's model and the upcasting registry from plain Java, in a module that javac alone
 * compiles. Nothing here runs a daemon; these are the settings, the names and the contracts a store implements.
 */
class PlainJavaDaemonModelTests {
    record OrderPlacedV1(String orderId) {}

    record OrderPlaced(String orderId, String channel) {}

    /** A store's side of an upcast: the stored body, read as a class or as JSON. */
    static final class StoredBody implements UpcastPayload {
        @Override
        public <T> T as(Class<T> type) { return type.cast(new OrderPlacedV1("order-1")); }

        @Override
        public String json() { return "{\"orderId\":\"order-1\"}"; }
    }

    static final class OrderPlacedUpcaster extends TypedEventUpcaster<OrderPlacedV1, OrderPlaced> {
        OrderPlacedUpcaster() {
            super(OrderPlacedV1.class, OrderPlaced.class);
        }

        @Override
        protected OrderPlaced upcast(OrderPlacedV1 old) { return new OrderPlaced(old.orderId(), "web"); }
    }

    static final class OrderPlacedJsonUpcaster extends JsonEventUpcaster<OrderPlaced> {
        OrderPlacedJsonUpcaster() {
            super(OrderPlaced.class);
        }

        @Override
        public String eventTypeName() { return "order_placed_v0"; }

        @Override
        protected OrderPlaced upcast(String json) { return new OrderPlaced("order-1", json.contains("orderId") ? "legacy" : "?"); }
    }

    /** A store's database as the model sees it: where a shard got to, and the highest sequence. */
    static final class OneShardDatabase implements EventDatabase {
        @Override public String identifier() { return "main"; }

        @Override public URI databaseUri() { return URI.create("postgresql://localhost/main"); }

        @Override public long projectionProgressFor(ShardName name) { return 120; }

        @Override public Long findEventStoreFloorAtTime(Instant timestamp) { return 80L; }

        @Override public long fetchHighestEventSequenceNumber() { return 500; }

        @Override public List<ShardState> allProjectionProgress() { return List.of(new ShardState("Orders:All", 120)); }
    }

    @Test
    void daemon_settings_are_set_fluently() {
        DaemonSettings settings = new DaemonSettings()
            .asyncMode(DaemonMode.HOT_COLD)
            .slowPollingTime(Duration.ofSeconds(2))
            .shardHeartbeatInterval(Duration.ofSeconds(5))
            .daemonLockId(9000);

        assertEquals(DaemonMode.HOT_COLD, settings.asyncMode());
        assertEquals(Duration.ofSeconds(2), settings.slowPollingTime());
        assertEquals(9000, settings.daemonLockId());

        ErrorHandlingOptions errors = new ErrorHandlingOptions().applyErrors(ProjectionErrorAction.PARK).skipUnknownEvents(true);
        assertEquals(ProjectionErrorAction.PARK, errors.applyErrors());
        assertFalse(errors.skipApplyErrors());
    }

    @Test
    void a_shard_name_has_the_stored_text() {
        assertEquals("Orders:All", new ShardName("Orders").identity());
        assertEquals("Orders:V2:All", new ShardName("Orders", ShardName.ALL, 2).identity());
        assertEquals("Orders:All:acme", ShardName.compose("Orders", ShardName.ALL, "acme").identity());
        assertEquals(new ShardName("Orders", ShardName.ALL, 2), ShardName.tryParse("Orders:V2:All"));
        assertNull(ShardName.tryParse("no shard"));

        // the advisory lock a .NET node takes for the same shard of the same schema
        assertEquals(ProjectionLockIds.compute("public", new ShardName("Trips"), 4444), 1184986436 + 4444);
    }

    @Test
    void async_options_decide_where_a_shard_starts() {
        var database = new OneShardDatabase();
        var name = new ShardName("Orders");

        AsyncOptions.Position stored = new AsyncOptions()
            .determineStartingPosition(500, name, ShardExecutionMode.CONTINUOUS, database);
        assertEquals(120, stored.floor());
        assertFalse(stored.shouldUpdateProgressFirst());

        AsyncOptions fromPresent = new AsyncOptions().batchSize(200).subscribeFromPresent();
        AsyncOptions.Position present = fromPresent.determineStartingPosition(500, name, ShardExecutionMode.CONTINUOUS, database);
        assertEquals(500, present.floor());
        assertTrue(present.shouldUpdateProgressFirst());
        assertEquals(400, fromPresent.maximumHopperSize());
    }

    @Test
    void an_event_page_computes_its_ceiling() {
        // a page that did not fill its batch has read everything up to the high-water mark
        var page = new EventPage(100);
        page.calculateCeiling(500, 2000);
        assertEquals(100, page.floor());
        assertEquals(2000, page.ceiling());
    }

    @Test
    void failures_are_classified_by_rules_the_store_adds_to() {
        var transientFailures = new TransientFailures()
            .addClassifier(e -> e instanceof IllegalMonitorStateException ? Boolean.TRUE : null);
        var conflicts = new ProgressionConflicts();

        assertTrue(transientFailures.isTransient(new IllegalMonitorStateException()));
        assertTrue(transientFailures.isTransient(new SQLTransientConnectionException("connection lost")));
        assertFalse(transientFailures.isTransient(new IllegalStateException()));

        ShardFailure failure = ShardFailure.of(new SQLTransientConnectionException("connection lost"), Instant.now(), false,
            transientFailures, conflicts);
        assertTrue(failure.isTransient());

        var projectionExceptions = new ProjectionExceptions(transientFailures)
            .registerTransientExceptionType(ArithmeticException.class);
        assertTrue(projectionExceptions.isExceptionTransient(new ArithmeticException()));
    }

    @Test
    void a_high_water_detector_needs_three_methods() {
        HighWaterDetector detector = new HighWaterDetector() {
            @Override public URI databaseUri() { return URI.create("postgresql://localhost/main"); }

            @Override public HighWaterStatistics detect() { return new HighWaterStatistics().currentMark(90).highestSequence(100); }

            @Override public HighWaterStatistics detectInSafeZone() { return detect(); }
        };

        assertEquals(100, detector.fetchCommittedHighWaterCeiling());
        assertEquals(90L, detector.detectForTenants(List.of("acme")).ceilingFor(null));
    }

    @Test
    void upcasts_are_registered_with_lambdas_or_classes() {
        var registry = new EventRegistry();
        registry.upcasters()
            .upcast(OrderPlacedV1.class, OrderPlaced.class, old -> new OrderPlaced(old.orderId(), "web"))
            .upcastJson("order_placed_v0", OrderPlaced.class, json -> new OrderPlaced("order-1", "legacy"));

        var byLambda = registry.upcasters().findTransformation("order_placed_v1");
        assertEquals(OrderPlaced.class, byLambda.eventType());
        assertEquals(new OrderPlaced("order-1", "web"), byLambda.upcast(new StoredBody()));
        assertEquals(new OrderPlaced("order-1", "legacy"),
            registry.upcasters().findTransformation("order_placed_v0").upcast(new StoredBody()));

        var byClass = new EventRegistry();
        byClass.upcasters().upcast(new OrderPlacedUpcaster(), new OrderPlacedJsonUpcaster());
        assertTrue(byClass.upcasters().isUpcastSource("order_placed_v1"));
        assertEquals(new OrderPlaced("order-1", "legacy"),
            byClass.upcasters().findTransformation("order_placed_v0").upcast(new StoredBody()));
    }
}
