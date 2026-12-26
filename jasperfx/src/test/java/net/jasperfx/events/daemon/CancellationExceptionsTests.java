package net.jasperfx.events.daemon;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.sql.SQLException;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

/**
 * {@code CancellationExceptionsTests} in EventTests/Daemon/TeardownExceptionHandlingTests.cs (JasperFx v3.38.1),
 * with the JVM's forms of each exception: an interrupt or a cancelled task for {@code OperationCanceledException},
 * a closed channel for {@code ObjectDisposedException}, a {@code SQLException} for {@code DbException}, and an
 * exception with the others suppressed on it for {@code AggregateException}. The other classes of that file run
 * the daemon's executions and are the daemon nodes'.
 */
class CancellationExceptionsTests {
    private static RuntimeException aggregateOf(Throwable... failures) {
        var aggregate = new RuntimeException("One or more errors occurred.");
        for (var failure : failures) aggregate.addSuppressed(failure);
        return aggregate;
    }

    @Test
    void plain_operation_canceled_is_cancellation_like() {
        assertTrue(CancellationExceptions.isCancellationLike(new InterruptedException()));
        assertTrue(CancellationExceptions.isCancellationLike(new CancellationException()));
    }

    @Test
    void wrapped_cancellation_is_cancellation_like() {
        var wrapped = new IllegalStateException("outer", new InterruptedException());
        assertTrue(CancellationExceptions.isCancellationLike(wrapped));
    }

    @Test
    void aggregated_cancellation_is_cancellation_like() {
        var aggregate = aggregateOf(new InterruptedException(), new CancellationException());
        assertTrue(CancellationExceptions.isCancellationLike(aggregate));
    }

    @Test
    void aggregate_containing_a_real_failure_is_not_cancellation_like() {
        var aggregate = aggregateOf(new InterruptedException(), new SQLException("check violation", "23514"));
        assertFalse(CancellationExceptions.isCancellationLike(aggregate));
    }

    @Test
    void object_disposed_is_cancellation_like() {
        assertTrue(CancellationExceptions.isCancellationLike(new ClosedChannelException()));
        assertTrue(CancellationExceptions.isCancellationLike(new AsynchronousCloseException()));
        assertTrue(CancellationExceptions.isCancellationLike(new ClosedByInterruptException()));
    }

    @ParameterizedTest
    @CsvSource(value = {
        "57014, true",   // query_canceled
        "08006, true",   // connection_failure
        "08003, true",   // connection_does_not_exist
        "23514, false",  // check_violation
        "42P01, false",  // undefined_table
        "NULL, false"}, nullValues = "NULL")
    void db_exceptions_classify_by_sql_state(String sqlState, boolean expected) {
        assertEquals(expected, CancellationExceptions.isCancellationLike(new SQLException("database failure", sqlState)));
    }

    @Test
    void wrapped_db_exception_classifies_by_the_inner_sql_state() {
        // the shape a store's command exception has: it wraps the driver's exception
        var cancelledUnderneath = new IllegalStateException("command failed", new SQLException("cancelled", "57014"));
        assertTrue(CancellationExceptions.isCancellationLike(cancelledUnderneath));

        var schemaProblemUnderneath = new IllegalStateException("command failed", new SQLException("check", "23514"));
        assertFalse(CancellationExceptions.isCancellationLike(schemaProblemUnderneath));
    }

    @Test
    void arbitrary_exceptions_are_not_cancellation_like() {
        assertFalse(CancellationExceptions.isCancellationLike(new ArithmeticException()));
        assertFalse(CancellationExceptions.isCancellationLike(new IllegalStateException()));
    }
}
