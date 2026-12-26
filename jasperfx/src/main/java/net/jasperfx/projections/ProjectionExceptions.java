package net.jasperfx.projections;

import java.sql.SQLException;
import java.util.Objects;
import net.jasperfx.events.daemon.ApplyEventException;
import net.jasperfx.events.daemon.TransientFailures;

/**
 * Whether a failure while a projection applied events may pass by itself, and whether it is the database's.
 * JasperFx's {@code ProjectionExceptions}.
 *
 * <p>JasperFx keeps the registered exception types in a static, for the process. A store keeps nothing in a
 * static here, so this is an instance the store owns, over the store's {@link TransientFailures}.
 */
public final class ProjectionExceptions {
    // Same bound as TransientFailures: nothing real is 32 levels deep
    private static final int MAX_DEPTH = 32;

    private final TransientFailures transientFailures;
    // Copy-on-write: a registration replaces the array under the lock, a read takes whichever is current
    private volatile Class<?>[] transientExceptionTypes = new Class<?>[0];
    private final Object locker = new Object();

    /** With transient-failure rules of its own, the built-in ones until a classifier is added. */
    public ProjectionExceptions() {
        this(new TransientFailures());
    }

    /** Over the store's transient-failure rules. */
    public ProjectionExceptions(TransientFailures transientFailures) {
        this.transientFailures = Objects.requireNonNull(transientFailures, "transientFailures");
    }

    /** The transient-failure rules this reads. */
    public TransientFailures transientFailures() { return transientFailures; }

    /** Registers an exception type as transient: a failure of that type or of a subtype is retried. */
    public ProjectionExceptions registerTransientExceptionType(Class<? extends Throwable> type) {
        Objects.requireNonNull(type, "type");
        synchronized (locker) {
            for (var existing : transientExceptionTypes) {
                if (existing == type) return this;
            }
            var next = new Class<?>[transientExceptionTypes.length + 1];
            System.arraycopy(transientExceptionTypes, 0, next, 0, transientExceptionTypes.length);
            next[transientExceptionTypes.length] = type;
            transientExceptionTypes = next;
        }
        return this;
    }

    /**
     * Whether a failure raised while events were applied is worth another attempt. An aggregate that cannot
     * begin with its first event is not, and neither is a failure already attributed to one event: that one is
     * the skipping path's, which records it as a dead letter.
     */
    public boolean isExceptionTransient(Throwable exception) {
        if (exception instanceof InvalidEventToStartAggregateException) return false;
        if (exception instanceof ApplyEventException) return false;

        for (var transientType : transientExceptionTypes) {
            if (transientType.isInstance(exception)) return true;
        }

        return transientFailures.isTransient(exception);
    }

    /**
     * Whether a failure is the database's and will not pass by itself: a database exception somewhere in it, and
     * nothing in it transient. Such a failure is not one event's fault, so skipping the event would only move
     * the same failure to the next one.
     */
    public boolean isSystemicDatabaseFailure(Throwable exception) {
        Objects.requireNonNull(exception, "exception");
        return containsDatabaseException(exception, 0) && !transientFailures.isTransient(exception);
    }

    private static boolean containsDatabaseException(Throwable exception, int depth) {
        if (depth > MAX_DEPTH) return false;
        if (exception instanceof SQLException) return true;

        for (var suppressed : exception.getSuppressed()) {
            if (containsDatabaseException(suppressed, depth + 1)) return true;
        }

        var cause = exception.getCause();
        return cause != null && cause != exception && containsDatabaseException(cause, depth + 1);
    }
}
