package net.jasperfx.events.daemon;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * EventTests/Daemon/ProgressionConflictTests.cs (JasperFx v3.38.1): the facts about the classification. Its two
 * facts that run subscription agents ({@code an_agent_stops_rather_than_pauses_on_a_wrapped_progression_conflict},
 * {@code two_copies_of_a_shard_racing_their_first_write_stop_the_loser_on_a_progression_conflict}) are the
 * daemon nodes'.
 *
 * <p>.NET keeps one list of store classifiers for the process; here a store owns its
 * {@code ProgressionConflicts}, and hands it to {@link ShardFailure#of}.
 */
class ProgressionConflictTests {
    private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");
    private static final String PROGRESSION_TABLE = "fake_event_progression";

    // What a store registers: a duplicate key on its own progression table, and nothing else
    private static final Function<Throwable, Boolean> RECOGNIZE_FAKE_PROGRESSION_TABLE =
        e -> e instanceof FakeUniqueViolation violation ? violation.tableName.equals(PROGRESSION_TABLE) : null;

    private final ProgressionConflicts theConflicts = new ProgressionConflicts().addClassifier(RECOGNIZE_FAKE_PROGRESSION_TABLE);

    /** The driver's exception for SQLSTATE 23505: a database exception that is not transient. */
    private static final class FakeUniqueViolation extends SQLException {
        final String tableName;

        FakeUniqueViolation(String tableName) {
            super("duplicate key value violates unique constraint \"pkey_" + tableName + "_name\"", "23505");
            this.tableName = tableName;
        }
    }

    /** The wrapper a store puts around every driver failure. */
    private static final class FakeStoreCommandException extends RuntimeException {
        FakeStoreCommandException(Throwable cause) {
            super("Command failure", cause);
        }
    }

    private static RuntimeException aggregateOf(Throwable... failures) {
        var aggregate = new RuntimeException("One or more errors occurred.");
        for (var failure : failures) aggregate.addSuppressed(failure);
        return aggregate;
    }

    private ShardFailure failureOf(Throwable exception) {
        return ShardFailure.of(exception, NOW, false, new TransientFailures(), theConflicts);
    }

    @Test
    void a_duplicate_key_on_the_progression_table_is_a_progression_conflict() {
        var failure = failureOf(new FakeStoreCommandException(new FakeUniqueViolation(PROGRESSION_TABLE)));

        assertEquals(ShardFailureCategory.PROGRESSION_OUT_OF_ORDER, failure.category());
        assertNull(failure.event());
        assertTrue(failure.rootExceptionType().contains("FakeUniqueViolation"));
        assertFalse(failure.isTransient());
    }

    @Test
    void a_duplicate_key_inside_an_aggregate_is_found() {
        var aggregate = aggregateOf(new TimeoutException("timeout"),
            new FakeStoreCommandException(new FakeUniqueViolation(PROGRESSION_TABLE)));

        assertTrue(theConflicts.isProgressionConflict(aggregate));
        assertEquals(ShardFailureCategory.PROGRESSION_OUT_OF_ORDER, failureOf(aggregate).category());
    }

    @Test
    void a_duplicate_key_on_a_projected_documents_table_is_not() {
        // a projection that inserts its own document twice is a defect of the projection: restarting can help
        var exception = new FakeStoreCommandException(new FakeUniqueViolation("mt_doc_trip"));

        assertFalse(theConflicts.isProgressionConflict(exception));
        assertEquals(ShardFailureCategory.OTHER, failureOf(exception).category());
    }

    @Test
    void the_shared_out_of_order_exception_is_still_a_conflict_with_no_classifier() {
        assertTrue(theConflicts.isProgressionConflict(new ProgressionProgressOutOfOrderException("Trip", 0, 5)));
        assertFalse(theConflicts.isProgressionConflict(new IllegalStateException("boom")));

        assertTrue(new ProgressionConflicts().isProgressionConflict(new ProgressionProgressOutOfOrderException("Trip", 0, 5)));
        assertTrue(ProgressionConflicts.isProgressionConflictByDefault(new ProgressionProgressOutOfOrderException("Trip", 0, 5)));
    }

    @Test
    void adding_the_same_classifier_twice_adds_it_once() {
        var before = theConflicts.classifierCount();

        theConflicts.addClassifier(RECOGNIZE_FAKE_PROGRESSION_TABLE);
        theConflicts.addClassifier(RECOGNIZE_FAKE_PROGRESSION_TABLE);

        assertEquals(before, theConflicts.classifierCount());
        assertTrue(theConflicts.isProgressionConflict(new FakeUniqueViolation(PROGRESSION_TABLE)));
    }

    /** JVM only: a store's classifiers are its own. */
    @Test
    void one_stores_classifier_does_not_reach_another_store() {
        var exception = new FakeStoreCommandException(new FakeUniqueViolation(PROGRESSION_TABLE));

        assertFalse(new ProgressionConflicts().isProgressionConflict(exception));
        assertEquals(ShardFailureCategory.OTHER, ShardFailure.of(exception, NOW).category());
    }
}
