package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import net.jasperfx.events.FakeEventDatabase;
import net.jasperfx.events.daemon.ShardExecutionMode;
import net.jasperfx.projections.AsyncOptions.Position;
import org.junit.jupiter.api.Test;

/** EventTests/Daemon/AsyncOptionsTests.cs (JasperFx v3.38.1). */
class AsyncOptionsTests {
    private final FakeEventDatabase theDatabase = new FakeEventDatabase();
    private final ShardName theName = new ShardName("Fake");

    private static Instant today() {
        return LocalDate.now(ZoneOffset.UTC).atStartOfDay().toInstant(ZoneOffset.UTC);
    }

    @Test
    void cache_limit_per_tenant_is_disabled_by_default() {
        assertEquals(0, new AsyncOptions().cacheLimitPerTenant());
    }

    @Test
    void hopper_defaults_to_two_pages() {
        assertEquals(1000, new AsyncOptions().maximumHopperSize());
    }

    @Test
    void hopper_default_follows_a_batch_size_set_later() {
        var options = new AsyncOptions().batchSize(100);
        assertEquals(200, options.maximumHopperSize());

        options.batchSize(250);
        assertEquals(500, options.maximumHopperSize());
    }

    @Test
    void explicit_hopper_wins_over_the_derived_default() {
        var options = new AsyncOptions().maximumHopperSize(5000).batchSize(100);
        assertEquals(5000, options.maximumHopperSize());
    }

    @Test
    void determine_starting_position_if_rebuild() {
        var options = new AsyncOptions();
        assertEquals(new Position(0, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.REBUILD, theDatabase));
    }

    @Test
    void determine_starting_position_if_continuous_and_no_other_constraints() {
        theDatabase.progress(111L);

        var options = new AsyncOptions();
        assertEquals(new Position(111L, false),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_present() {
        var options = new AsyncOptions();
        options.subscribeFromPresent();

        assertEquals(new Position(2000L, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void do_not_match_on_database_name() {
        theDatabase.progress(111L);
        theDatabase.identifier = "One";

        var options = new AsyncOptions();
        options.subscribeFromPresent("Two");

        assertEquals(new Position(111L, false),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void do_match_on_database_name() {
        theDatabase.progress(111L);
        theDatabase.identifier = "One";

        var options = new AsyncOptions();
        options.subscribeFromPresent("One");

        assertEquals(new Position(2000L, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_time_hit_with_no_prior() {
        theDatabase.progress(0);
        theDatabase.identifier = "One";
        var subscriptionTime = today();
        theDatabase.floorsAtTime.put(subscriptionTime, 222L);

        var options = new AsyncOptions();
        options.subscribeFromTime(subscriptionTime);

        assertEquals(new Position(222L, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_time_miss_with_no_prior() {
        theDatabase.progress(0);
        theDatabase.identifier = "One";
        var subscriptionTime = today();

        var options = new AsyncOptions();
        options.subscribeFromTime(subscriptionTime);

        assertEquals(new Position(0, false),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_time_hit_with_prior_lower_than_threshold() {
        theDatabase.progress(200L);
        theDatabase.identifier = "One";
        var subscriptionTime = today();
        theDatabase.floorsAtTime.put(subscriptionTime, 222L);

        var options = new AsyncOptions();
        options.subscribeFromTime(subscriptionTime);

        assertEquals(new Position(222L, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_time_hit_with_prior_higher_than_threshold() {
        theDatabase.progress(500L);
        theDatabase.identifier = "One";
        var subscriptionTime = today();
        theDatabase.floorsAtTime.put(subscriptionTime, 222L);

        var options = new AsyncOptions();
        options.subscribeFromTime(subscriptionTime);

        assertEquals(new Position(500L, false),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_time_hit_with_prior_higher_than_threshold_and_rebuild() {
        theDatabase.progress(500L);
        theDatabase.identifier = "One";
        var subscriptionTime = today();
        theDatabase.floorsAtTime.put(subscriptionTime, 222L);

        var options = new AsyncOptions();
        options.subscribeFromTime(subscriptionTime);

        assertEquals(new Position(222L, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.REBUILD, theDatabase));
    }

    @Test
    void subscribe_from_sequence_hit_with_no_prior() {
        theDatabase.progress(100);
        theDatabase.identifier = "One";

        var options = new AsyncOptions();
        options.subscribeFromSequence(222L);

        assertEquals(new Position(222L, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_sequence_miss_with_no_prior() {
        theDatabase.progress(0);
        theDatabase.identifier = "One";

        var options = new AsyncOptions();
        options.subscribeFromSequence(222L);

        assertEquals(new Position(222L, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_sequence_hit_with_prior_lower_than_threshold() {
        theDatabase.progress(200L);
        theDatabase.identifier = "One";

        var options = new AsyncOptions();
        options.subscribeFromSequence(222L);

        assertEquals(new Position(222L, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_sequence_hit_with_prior_higher_than_threshold() {
        theDatabase.progress(500L);
        theDatabase.identifier = "One";

        var options = new AsyncOptions();
        options.subscribeFromSequence(222L);

        assertEquals(new Position(500L, false),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void subscribe_from_sequence_hit_with_prior_higher_than_threshold_and_rebuild() {
        theDatabase.progress(500L);
        theDatabase.identifier = "One";

        var options = new AsyncOptions();
        options.subscribeFromSequence(222L);

        assertEquals(new Position(222L, true),
            options.determineStartingPosition(2000L, theName, ShardExecutionMode.REBUILD, theDatabase));
    }

    @Test
    void transition_from_inline_to_async_no_initial_progress() {
        theDatabase.progress(0);
        theDatabase.highestSequence = 1234L;

        var options = new AsyncOptions();
        options.subscribeAsInlineToAsync();

        assertEquals(new Position(1234L, true),
            options.determineStartingPosition(1000L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }

    @Test
    void transition_from_inline_to_async_but_there_is_initial_progress() {
        theDatabase.progress(1000L);
        theDatabase.highestSequence = 2005L;

        var options = new AsyncOptions();
        options.subscribeAsInlineToAsync();

        assertEquals(new Position(1000L, false),
            options.determineStartingPosition(2003L, theName, ShardExecutionMode.CONTINUOUS, theDatabase));
    }
}
