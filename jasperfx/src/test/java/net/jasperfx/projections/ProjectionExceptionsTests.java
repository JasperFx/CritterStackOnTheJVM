package net.jasperfx.projections;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import net.jasperfx.events.AEvent;
import net.jasperfx.events.Event;
import net.jasperfx.events.daemon.ApplyEventException;
import org.junit.jupiter.api.Test;

/**
 * EventTests/Projections/ProjectionExceptionsTests.cs (JasperFx v3.38.1). The registered types and the store's
 * classifiers are an instance's here, so every test makes its own.
 */
class ProjectionExceptionsTests {
    private final ProjectionExceptions theExceptions = new ProjectionExceptions();

    static class SimpleAggregate {}

    static class DatabaseException extends RuntimeException {}

    static class ClassifiedException extends RuntimeException {
        static Boolean classify(Throwable e) { return e instanceof ClassifiedException ? true : null; }
    }

    /** A database exception that is not transient by its type, which a store's classifier says is. */
    static class ClassifiedDriverException extends SQLException {
        ClassifiedDriverException() { super("busy"); }

        static Boolean classify(Throwable e) { return e instanceof ClassifiedDriverException ? true : null; }
    }

    private static SQLException driverException(boolean isTransient) {
        return isTransient ? new SQLTransientConnectionException("driver failure") : new SQLException("driver failure");
    }

    /** The wrapper a store puts around every driver failure. */
    static class StoreCommandException extends RuntimeException {
        StoreCommandException(Throwable cause) { super("store command failed", cause); }
    }

    private static ApplyEventException applyFailure(Throwable inner) {
        return new ApplyEventException(
            Event.of(new AEvent()).id(UUID.randomUUID()).sequence(1).streamId(UUID.randomUUID()), inner);
    }

    @Test
    void is_transient_exception() {
        theExceptions.registerTransientExceptionType(DatabaseException.class);
        theExceptions.registerTransientExceptionType(ArithmeticException.class);

        assertTrue(theExceptions.isExceptionTransient(new DatabaseException()));
        assertTrue(theExceptions.isExceptionTransient(new ArithmeticException()));
        assertFalse(theExceptions.isExceptionTransient(new ClassFormatError()));
        assertFalse(theExceptions.isExceptionTransient(new IllegalStateException()));
        assertFalse(theExceptions.isExceptionTransient(
            new InvalidEventToStartAggregateException(SimpleAggregate.class, SimpleAggregate.class, SimpleAggregate.class)));
    }

    @Test
    void a_driver_exception_reporting_itself_transient_is_transient_without_registration() {
        assertTrue(theExceptions.isExceptionTransient(driverException(true)));
    }

    @Test
    void a_permanent_driver_exception_is_not_transient() {
        assertFalse(theExceptions.isExceptionTransient(driverException(false)));
    }

    @Test
    void a_transient_fault_wrapped_by_the_store_is_transient() {
        assertTrue(theExceptions.isExceptionTransient(new StoreCommandException(driverException(true))));
        assertFalse(theExceptions.isExceptionTransient(new StoreCommandException(driverException(false))));
    }

    @Test
    void timeouts_are_transient() {
        assertTrue(theExceptions.isExceptionTransient(new TimeoutException()));
    }

    @Test
    void a_store_classifier_is_consulted() {
        theExceptions.transientFailures().addClassifier(ClassifiedException::classify);

        assertTrue(theExceptions.isExceptionTransient(new ClassifiedException()));
    }

    @Test
    void an_apply_event_exception_is_never_transient() {
        // already attributed to one event: it is the skipping path's whatever caused it
        assertFalse(theExceptions.isExceptionTransient(applyFailure(driverException(true))));
    }

    @Test
    void a_permanent_driver_exception_is_a_systemic_database_failure() {
        assertTrue(theExceptions.isSystemicDatabaseFailure(driverException(false)));
    }

    @Test
    void a_permanent_driver_exception_wrapped_by_the_store_and_the_daemon_is_systemic() {
        assertTrue(theExceptions.isSystemicDatabaseFailure(applyFailure(new StoreCommandException(driverException(false)))));

        var aggregate = new RuntimeException("One or more errors occurred.");
        aggregate.addSuppressed(applyFailure(driverException(false)));
        assertTrue(theExceptions.isSystemicDatabaseFailure(aggregate));
    }

    @Test
    void a_transient_driver_exception_is_not_systemic() {
        assertFalse(theExceptions.isSystemicDatabaseFailure(applyFailure(driverException(true))));
    }

    @Test
    void the_projections_own_exception_is_not_systemic() {
        assertFalse(theExceptions.isSystemicDatabaseFailure(applyFailure(new IllegalStateException())));
        assertFalse(theExceptions.isSystemicDatabaseFailure(new ArithmeticException()));
    }

    @Test
    void a_store_classifier_calling_a_driver_exception_transient_keeps_it_out_of_the_systemic_path() {
        theExceptions.transientFailures().addClassifier(ClassifiedDriverException::classify);

        assertFalse(theExceptions.isSystemicDatabaseFailure(applyFailure(new ClassifiedDriverException())));
    }

    /** JVM only: what one store registers, another store does not see. */
    @Test
    void registered_types_are_the_instances_own() {
        theExceptions.registerTransientExceptionType(DatabaseException.class);

        assertFalse(new ProjectionExceptions().isExceptionTransient(new DatabaseException()));
    }
}
