package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import net.jasperfx.events.FakeEventDatabase;
import net.jasperfx.events.daemon.ShardExecutionMode;
import org.junit.jupiter.api.Test;

/** EventTests/Projections/ProjectionStartFloorTests.cs (JasperFx v3.38.1). */
class ProjectionStartFloorTests {
    private static final ShardName TRIPS = new ShardName("Trips");

    private static FakeEventDatabase databaseWith() {
        return new FakeEventDatabase();
    }

    private static FakeEventDatabase databaseWith(Long storedFloor, long progress) {
        var database = new FakeEventDatabase().progress(progress);
        if (storedFloor != null) database.storedFloor("Trips", null, storedFloor);
        return database;
    }

    /** A store that has not implemented the floor seam: both calls are refused. */
    private static FakeEventDatabase databaseWithoutTheSeam(long progress) {
        return new FakeEventDatabase().progress(progress).withoutFloors();
    }

    @Test
    void a_rebuild_starts_at_zero_by_default() {
        assertEquals(0, new AsyncOptions().determineRebuildFloor(TRIPS, databaseWith()));
    }

    @Test
    void a_rebuild_honours_a_configured_sequence_floor() {
        var options = new AsyncOptions().subscribeFromSequence(1000);

        assertEquals(1000, options.determineRebuildFloor(TRIPS, databaseWith()));
    }

    @Test
    void a_rebuild_honours_a_configured_time_floor() {
        var at = Instant.now().minus(Duration.ofDays(3));
        var database = databaseWith();
        database.floorsAtTime.put(at, 777L);

        var options = new AsyncOptions().subscribeFromTime(at);

        assertEquals(777, options.determineRebuildFloor(TRIPS, database));
    }

    @Test
    void a_rebuild_ignores_a_floor_configured_for_another_database() {
        var options = new AsyncOptions().subscribeFromSequence(1000, "other");

        assertEquals(0, options.determineRebuildFloor(TRIPS, databaseWith()));
    }

    @Test
    void a_rebuild_starts_from_a_stored_floor() {
        assertEquals(500, new AsyncOptions().determineRebuildFloor(TRIPS, databaseWith(500L, 0)));
    }

    @Test
    void a_stored_floor_wins_over_a_configured_sequence_floor() {
        var options = new AsyncOptions().subscribeFromSequence(1000);
        var database = databaseWith(500L, 200);

        assertEquals(500, options.determineRebuildFloor(TRIPS, database));

        var position = options.determineStartingPosition(5000, TRIPS, ShardExecutionMode.CONTINUOUS, database);
        assertEquals(500, position.floor());
        assertTrue(position.shouldUpdateProgressFirst());
    }

    @Test
    void progress_past_a_stored_floor_is_kept() {
        var position = new AsyncOptions().determineStartingPosition(5000, TRIPS,
            ShardExecutionMode.CONTINUOUS, databaseWith(500L, 900));

        assertEquals(900, position.floor());
        assertFalse(position.shouldUpdateProgressFirst());
    }

    @Test
    void from_present_ignores_a_stored_floor() {
        var database = databaseWith(500L, 0);

        var position = new AsyncOptions().subscribeFromPresent()
            .determineStartingPosition(5000, TRIPS, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(5000, position.floor());
        assertEquals(List.of(), database.fetchedFloors);
    }

    @Test
    void a_store_without_the_seam_keeps_the_configured_behaviour() {
        var options = new AsyncOptions().subscribeFromSequence(1000);
        var database = databaseWithoutTheSeam(10);

        assertEquals(1000, options.determineRebuildFloor(TRIPS, database));
        assertEquals(1000, options.determineStartingPosition(5000, TRIPS, ShardExecutionMode.CONTINUOUS, database).floor());
        assertEquals(10,
            new AsyncOptions().determineStartingPosition(5000, TRIPS, ShardExecutionMode.CONTINUOUS, database).floor());
    }

    @Test
    void the_first_run_pins_the_high_water_as_the_floor() {
        var database = databaseWith();

        var position = new AsyncOptions().subscribeFromFirstRun()
            .determineStartingPosition(5000, TRIPS, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(5000, position.floor());
        assertTrue(position.shouldUpdateProgressFirst());
        assertEquals(5000L, position.pinnedFloor());
    }

    @Test
    void concurrent_first_runs_all_use_the_stored_winner() {
        // another node stored its floor first: this node's value is refused and the winner's comes back
        var database = databaseWith();
        database.floorStoredFirst = 4000L;

        var position = new AsyncOptions().subscribeFromFirstRun()
            .determineStartingPosition(5000, TRIPS, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(4000, position.floor());
    }

    @Test
    void a_later_start_reads_the_stored_floor_and_pins_nothing() {
        var database = databaseWith(4000L, 4500);

        var position = new AsyncOptions().subscribeFromFirstRun()
            .determineStartingPosition(9000, TRIPS, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(4500, position.floor());
        assertNull(position.pinnedFloor());
        assertEquals(List.of(), database.floorsSet);
    }

    @Test
    void a_first_run_projection_rebuilds_from_its_floor() {
        assertEquals(4000,
            new AsyncOptions().subscribeFromFirstRun().determineRebuildFloor(TRIPS, databaseWith(4000L, 0)));
    }

    @Test
    void first_run_on_a_store_without_the_seam_fails_loudly() {
        assertThrows(UnsupportedOperationException.class, () -> new AsyncOptions().subscribeFromFirstRun()
            .determineStartingPosition(5000, TRIPS, ShardExecutionMode.CONTINUOUS, databaseWithoutTheSeam(0)));
    }

    @Test
    void the_floor_is_keyed_by_projection_name_without_version_plus_tenant() {
        var database = databaseWith();
        var v2ForTenant = ShardName.compose("Trips", ShardName.ALL, "acme", 2);

        new AsyncOptions().subscribeFromFirstRun()
            .determineStartingPosition(42, v2ForTenant, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(List.of("Trips|acme"), database.fetchedFloors);
        assertEquals(List.of("Trips|acme=42"), database.floorsSet);
    }
}
