package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.jasperfx.events.BackfillRun;
import net.jasperfx.events.EventRangeCursor;
import net.jasperfx.events.EventRangeMarks;
import net.jasperfx.events.FakeEventDatabase;
import net.jasperfx.events.daemon.ShardExecutionMode;
import org.junit.jupiter.api.Test;

/** EventTests/Projections/PriorVersionMarkTests.cs (JasperFx v3.38.1). */
class PriorVersionMarkTests {
    private static final String BACKFILL = "line-total";
    private static final ShardName TRIPS_V2 = new ShardName("Trips", ShardName.ALL, 2);
    private static final String KEY = EventRangeMarks.backfillKey("Trips", BACKFILL);

    private static FakeEventDatabase databaseWith(ShardState... progress) {
        return new FakeEventDatabase().progress(progress);
    }

    @Test
    void the_first_start_captures_the_prior_versions_progression_and_starts_there() {
        var database = databaseWith(new ShardState("Trips:All", 900));

        var position = new AsyncOptions().subscribeFromPriorVersionMark(BACKFILL)
            .determineStartingPosition(5000, TRIPS_V2, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(900, position.floor());
        assertTrue(position.shouldUpdateProgressFirst());
        assertEquals(900L, database.marks.get(FakeEventDatabase.key(KEY, null)));
    }

    @Test
    void a_mark_the_backfill_job_stored_first_wins_over_the_prior_versions_later_progress() {
        var database = databaseWith(new ShardState("Trips:All", 900)).mark(KEY, null, 400);

        var position = new AsyncOptions().subscribeFromPriorVersionMark(BACKFILL)
            .determineStartingPosition(5000, TRIPS_V2, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(400, position.floor());
    }

    @Test
    void the_highest_prior_version_is_the_one_that_counts() {
        var database = databaseWith(
            new ShardState("Trips:All", 300),
            new ShardState("Trips:V3:All", 700),
            new ShardState("Other:All", 5000));

        var mark = EventRangeMarks.captureBackfillCeiling(database, new ShardName("Trips", ShardName.ALL, 4), BACKFILL);

        assertEquals(700, mark);
    }

    @Test
    void progress_past_the_mark_is_kept() {
        var database = databaseWith(new ShardState("Trips:All", 900), new ShardState(TRIPS_V2.identity(), 1200))
            .mark(KEY, null, 400);

        var position = new AsyncOptions().subscribeFromPriorVersionMark(BACKFILL)
            .determineStartingPosition(5000, TRIPS_V2, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(1200, position.floor());
        assertFalse(position.shouldUpdateProgressFirst());
    }

    @Test
    void without_a_prior_version_the_mark_is_the_shards_own_progression() {
        var trips = new ShardName("Trips");
        var database = databaseWith(new ShardState(trips.identity(), 650));

        assertEquals(650, EventRangeMarks.captureBackfillCeiling(database, trips, BACKFILL));
    }

    @Test
    void a_stored_floor_below_the_mark_does_not_pull_the_start_back() {
        var database = databaseWith().mark(KEY, null, 400).storedFloor("Trips", null, 100);

        var position = new AsyncOptions().subscribeFromPriorVersionMark(BACKFILL)
            .determineStartingPosition(5000, TRIPS_V2, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(400, position.floor());
    }

    @Test
    void a_stored_floor_above_the_mark_still_wins() {
        var database = databaseWith().mark(KEY, null, 400).storedFloor("Trips", null, 800);

        var position = new AsyncOptions().subscribeFromPriorVersionMark(BACKFILL)
            .determineStartingPosition(5000, TRIPS_V2, ShardExecutionMode.CONTINUOUS, database);

        assertEquals(800, position.floor());
    }

    @Test
    void a_rebuild_replays_from_zero() {
        var options = new AsyncOptions().subscribeFromPriorVersionMark(BACKFILL);
        var database = databaseWith().mark(KEY, null, 400);

        assertEquals(0, options.determineRebuildFloor(TRIPS_V2, database));
    }

    @Test
    void each_tenant_gets_its_own_mark() {
        var database = databaseWith(
            new ShardState(new ShardName("Trips", ShardName.ALL, 1, "a").identity(), 100),
            new ShardState(new ShardName("Trips", ShardName.ALL, 1, "b").identity(), 200));
        var options = new AsyncOptions().subscribeFromPriorVersionMark(BACKFILL);

        assertEquals(100, options.determineStartingPosition(0, new ShardName("Trips", ShardName.ALL, 2, "a"),
            ShardExecutionMode.CONTINUOUS, database).floor());
        assertEquals(200, options.determineStartingPosition(0, new ShardName("Trips", ShardName.ALL, 2, "b"),
            ShardExecutionMode.CONTINUOUS, database).floor());

        assertEquals(100L, database.marks.get(FakeEventDatabase.key(KEY, "a")));
        assertEquals(200L, database.marks.get(FakeEventDatabase.key(KEY, "b")));
    }

    @Test
    void a_store_without_the_marks_fails_the_start_rather_than_replaying_history() {
        var database = databaseWith().withoutMarks();

        assertThrows(UnsupportedOperationException.class, () -> new AsyncOptions()
            .subscribeFromPriorVersionMark(BACKFILL)
            .determineStartingPosition(5000, TRIPS_V2, ShardExecutionMode.CONTINUOUS, database));
    }

    @Test
    void a_backfill_run_from_the_marks_resumes_after_the_stored_cursor() {
        var database = databaseWith().mark(KEY, null, 400).mark(EventRangeMarks.cursorKey(KEY), null, 150);

        var run = BackfillRun.fromMarks(database, TRIPS_V2, BACKFILL, null);

        assertEquals("Trips", run.projectionName());
        assertEquals("backfill:Trips:line-total", run.ceilingKey());
        assertEquals("backfill:Trips:line-total:cursor", run.cursorKey());
        assertEquals(List.of(new EventRangeCursor(null, 150, 400)), run.cursors());
    }

    @Test
    void the_mark_keys() {
        assertEquals("rewrite:encrypt", EventRangeMarks.rewriteKey("encrypt"));
        assertEquals("backfill:Trips:year", EventRangeMarks.backfillKey("Trips", "year"));
        assertEquals("rewrite:encrypt:cursor", EventRangeMarks.cursorKey("rewrite:encrypt"));
    }

    @Test
    void no_starting_position_is_not_the_prior_version_mark() {
        var options = new AsyncOptions();

        assertFalse(options.startsFromPriorVersionMark());
        assertNull(options.priorVersionMarkBackfillName());
        assertNull(options.priorVersionMarkBackfillName("db1"));
    }

    @Test
    void prior_version_mark_for_every_database() {
        var options = new AsyncOptions();
        options.subscribeFromPriorVersionMark(BACKFILL);

        assertTrue(options.startsFromPriorVersionMark());
        assertEquals(BACKFILL, options.priorVersionMarkBackfillName());
        assertEquals(BACKFILL, options.priorVersionMarkBackfillName("db1"));
    }

    @Test
    void prior_version_mark_for_one_database_only() {
        var options = new AsyncOptions();
        options.subscribeFromPriorVersionMark(BACKFILL, "db1");

        assertTrue(options.startsFromPriorVersionMark());
        assertNull(options.priorVersionMarkBackfillName());
        assertEquals(BACKFILL, options.priorVersionMarkBackfillName("DB1"));
        assertNull(options.priorVersionMarkBackfillName("db2"));
    }

    @Test
    void a_database_rule_wins_over_the_prior_version_mark_for_every_database() {
        var options = new AsyncOptions();
        options.subscribeFromPriorVersionMark(BACKFILL);
        options.subscribeFromPresent("db1");

        assertTrue(options.startsFromPriorVersionMark());
        assertNull(options.priorVersionMarkBackfillName("db1"));
        assertEquals(BACKFILL, options.priorVersionMarkBackfillName("db2"));
    }

    @Test
    void another_starting_position_is_not_the_prior_version_mark() {
        var options = new AsyncOptions();
        options.subscribeFromPresent();

        assertFalse(options.startsFromPriorVersionMark());
        assertNull(options.priorVersionMarkBackfillName());
    }
}
