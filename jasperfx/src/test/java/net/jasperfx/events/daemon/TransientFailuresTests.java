package net.jasperfx.events.daemon;

import static org.junit.jupiter.api.Assertions.*;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.SocketException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.NoSuchFileException;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.Event;
import org.junit.jupiter.api.Test;

/**
 * EventTests/Daemon/TransientFailuresTests.cs (JasperFx v3.38.1), both of its classes: the second,
 * {@code TransientFailures_cancelled_statements_and_broken_sockets}, is the second half here.
 *
 * <p>The JVM's forms: a driver says a failure is transient by throwing a {@code SQLTransientException} or a
 * {@code SQLRecoverableException} where an ADO.NET driver sets {@code DbException.IsTransient}; a socket closed
 * under a call is a {@code SocketException} or a {@code ClosedChannelException} where .NET throws
 * {@code ObjectDisposedException}. .NET keeps one list of store classifiers for the process; here a store owns
 * its {@code TransientFailures}, so every test makes its own. The two facts about the JSON form of a failure
 * ({@code a_failure_serialized_before_the_flag_existed_reads_back_as_not_transient},
 * {@code the_flag_survives_a_round_trip}) belong to whoever serializes one: this module has no serializer.
 */
class TransientFailuresTests {
    private static final Instant NOW = Instant.parse("2026-10-14T12:00:00Z");

    private final TransientFailures theFailures = new TransientFailures();

    private static Event<AEvent> anEvent() {
        return Event.of(new AEvent()).id(UUID.randomUUID()).sequence(42).streamId(UUID.randomUUID()).eventTypeName("a_event");
    }

    private static RuntimeException aggregateOf(Throwable... failures) {
        var aggregate = new RuntimeException("One or more errors occurred.");
        for (var failure : failures) aggregate.addSuppressed(failure);
        return aggregate;
    }

    @Test
    void a_driver_exception_that_reports_itself_transient_is_transient() {
        assertTrue(theFailures.isTransient(new SQLTransientConnectionException("driver failure")));
        assertTrue(theFailures.isTransient(new SQLRecoverableException("driver failure")));
    }

    @Test
    void a_driver_exception_that_does_not_is_not() {
        assertFalse(theFailures.isTransient(new SQLException("driver failure")));
        assertFalse(theFailures.isTransient(new SQLSyntaxErrorException("driver failure")));
    }

    @Test
    void timeouts_and_network_failures_are_transient() {
        assertTrue(theFailures.isTransient(new TimeoutException()));
        assertTrue(theFailures.isTransient(new SocketException()));
        assertTrue(theFailures.isTransient(new IOException("Unable to read data from the transport connection")));
        assertTrue(theFailures.isTransient(new EOFException()));
    }

    @Test
    void file_system_failures_are_not() {
        assertFalse(theFailures.isTransient(new FileNotFoundException()));
        assertFalse(theFailures.isTransient(new NoSuchFileException("missing")));
    }

    @Test
    void an_ordinary_exception_is_not() {
        assertFalse(theFailures.isTransient(new IllegalStateException()));
        assertFalse(theFailures.isTransient(new ArithmeticException()));
    }

    @Test
    void finds_a_transient_fault_wrapped_in_a_store_exception() {
        // the shape a store's command exception has: the driver's fault is one or two levels down
        var wrapped = new IllegalStateException("projection batch failed",
            new IllegalStateException("command failed", new SQLTransientConnectionException("driver failure")));

        assertTrue(theFailures.isTransient(wrapped));
    }

    @Test
    void finds_a_transient_fault_inside_an_aggregate() {
        assertTrue(theFailures.isTransient(aggregateOf(new ArithmeticException(), new TimeoutException())));
        assertFalse(theFailures.isTransient(aggregateOf(new ArithmeticException())));
    }

    @Test
    void the_shard_failure_carries_the_classification() {
        var poolExhausted = ShardFailure.of(
            new IllegalStateException("The connection pool has been exhausted", new TimeoutException()), NOW);
        assertEquals(ShardFailureCategory.OTHER, poolExhausted.category());
        assertTrue(poolExhausted.isTransient());

        var missingColumn = ShardFailure.of(new SQLException("column \"x\" does not exist", "42703"), NOW);
        assertEquals(ShardFailureCategory.OTHER, missingColumn.category());
        assertFalse(missingColumn.isTransient());
    }

    @Test
    void the_classification_is_independent_of_the_category() {
        // an apply failure caused by a database timeout while the projection loaded a document
        var failure = ShardFailure.of(new ApplyEventException(anEvent(), new TimeoutException()), NOW);

        assertEquals(ShardFailureCategory.APPLY_EVENT, failure.category());
        assertTrue(failure.isTransient());

        assertFalse(ShardFailure.of(new ApplyEventException(anEvent(), new ArithmeticException()), NOW).isTransient());
    }

    private static final class WeakDriverException extends RuntimeException {
        WeakDriverException() {
            super("a driver that does not say what is transient");
        }
    }

    @Test
    void a_store_classifier_can_mark_its_driver_exception_transient() {
        assertFalse(theFailures.isTransient(new WeakDriverException()));

        theFailures.addClassifier(e -> e instanceof WeakDriverException ? true : null);

        assertTrue(theFailures.isTransient(new WeakDriverException()));
        assertTrue(theFailures.isTransient(new IllegalStateException("wrapped", new WeakDriverException())));
    }

    private static final class DeadlineException extends TimeoutException {
        DeadlineException() {
            super("a timeout this store knows will never clear");
        }
    }

    @Test
    void a_store_classifier_overrides_the_built_in_rules_for_what_it_recognizes() {
        assertTrue(theFailures.isTransient(new DeadlineException()));

        theFailures.addClassifier(e -> e instanceof DeadlineException ? false : null);

        assertFalse(theFailures.isTransient(new DeadlineException()));
        assertTrue(theFailures.isTransient(new TimeoutException())); // the rest is still the built-in rules
    }

    /** JVM only: a store's classifiers are its own, which is what lets two stores share a JVM. */
    @Test
    void one_stores_classifier_does_not_reach_another_store() {
        theFailures.addClassifier(e -> e instanceof WeakDriverException ? true : null);

        assertFalse(new TransientFailures().isTransient(new WeakDriverException()));
        assertFalse(TransientFailures.isTransientByDefault(new WeakDriverException()));
    }

    /** JVM only: the classification a store's rules give is what the shard failure records. */
    @Test
    void the_shard_failure_takes_a_stores_classifiers() {
        theFailures.addClassifier(e -> e instanceof WeakDriverException ? true : null);

        assertTrue(ShardFailure.of(new WeakDriverException(), NOW, false, theFailures, new ProgressionConflicts()).isTransient());
        assertFalse(ShardFailure.of(new WeakDriverException(), NOW).isTransient());
    }

    // TransientFailures_cancelled_statements_and_broken_sockets

    private static SQLException queryCanceled() {
        return new SQLException("canceling statement due to user request", "57014");
    }

    private static SQLException missingColumn() {
        return new SQLException("column \"x\" does not exist", "42703");
    }

    @Test
    void a_cancelled_statement_is_transient() {
        assertTrue(theFailures.isTransient(queryCanceled()));
    }

    @Test
    void a_cancelled_statement_wrapped_in_a_store_exception_is_transient() {
        var wrapped = new IllegalStateException("Command failure", queryCanceled());

        assertTrue(theFailures.isTransient(wrapped));
        assertTrue(ShardFailure.of(wrapped, Instant.parse("2026-12-05T12:00:00Z")).isTransient());
    }

    @Test
    void other_permanent_sql_states_are_still_not_transient() {
        assertFalse(theFailures.isTransient(missingColumn()));
    }

    @Test
    void a_disposed_socket_is_transient() {
        var closed = new SocketException("Socket closed");

        assertTrue(theFailures.isTransient(closed));
        assertTrue(theFailures.isTransient(new IllegalStateException("batch failed", closed)));
        assertTrue(ShardFailure.of(closed, NOW).isTransient());
    }

    @Test
    void network_streams_count_as_sockets() {
        assertTrue(theFailures.isTransient(new ClosedChannelException()));
        assertTrue(theFailures.isTransient(new javax.net.ssl.SSLException("Connection or outbound has closed")));
    }

    @Test
    void any_other_disposed_object_is_not_transient() {
        assertFalse(theFailures.isTransient(new IllegalStateException("The session is closed")));
    }

    @Test
    void neither_is_transient_when_the_shard_was_being_stopped() {
        assertFalse(theFailures.isTransient(queryCanceled(), true));
        assertFalse(theFailures.isTransient(new ClosedChannelException(), true));
        assertFalse(theFailures.isTransient(new InterruptedException(), true));

        assertFalse(ShardFailure.of(queryCanceled(), NOW, true).isTransient());
        assertTrue(ShardFailure.of(queryCanceled(), NOW, false).isTransient());
    }

    @Test
    void a_stop_does_not_change_a_failure_that_is_not_its_doing() {
        assertTrue(theFailures.isTransient(new TimeoutException(), true));
        assertFalse(theFailures.isTransient(missingColumn(), true));
    }
}
