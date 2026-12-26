package net.jasperfx.events.daemon;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Whether a failure is one that may pass by itself: a dropped connection, a timeout, a cancelled statement.
 * JasperFx's {@code TransientFailures}.
 *
 * <p>In .NET the store's classifiers are registered in a static. Here they belong to an instance the store
 * owns, because two stores in one JVM may talk to different drivers. {@link #isTransientByDefault(Throwable)}
 * is the built-in rule with no classifier.
 *
 * <p>The built-in rule knows what the JDK says about a database error: {@link SQLTransientException},
 * {@link SQLRecoverableException} and the SQLSTATE of a cancelled statement. A driver that raises one exception
 * type for everything needs the store's classifier to say which of its errors are transient.
 */
public final class TransientFailures {
    private static final String QUERY_CANCELED_SQL_STATE = "57014";

    @SuppressWarnings("unchecked")
    private volatile Function<Throwable, Boolean>[] classifiers = new Function[0];
    private final Object locker = new Object();

    /**
     * Adds a classifier, asked before the built-in rule for every exception of a failure: true or false is its
     * verdict, null means it does not know the exception. Adding the same classifier twice adds it once.
     */
    @SuppressWarnings("unchecked")
    public TransientFailures addClassifier(Function<Throwable, Boolean> classifier) {
        Objects.requireNonNull(classifier, "classifier");
        synchronized (locker) {
            for (var existing : classifiers) {
                if (existing.equals(classifier)) return this;
            }
            var next = new Function[classifiers.length + 1];
            System.arraycopy(classifiers, 0, next, 0, classifiers.length);
            next[classifiers.length] = classifier;
            classifiers = next;
        }
        return this;
    }

    /** Whether the failure, or anything it wraps, is transient. */
    public boolean isTransient(Throwable exception) {
        Objects.requireNonNull(exception, "exception");
        var current = classifiers;
        return FailureGraph.any(exception, e -> classify(e, current));
    }

    /**
     * The same, for a failure seen while the shard was being stopped: a cancellation then is the stop's own doing
     * and not a fault that may pass.
     */
    public boolean isTransient(Throwable exception, boolean shardWasStopping) {
        Objects.requireNonNull(exception, "exception");
        if (shardWasStopping && CancellationExceptions.isCancellationLike(exception)) return false;
        return isTransient(exception);
    }

    /** The built-in rule alone, with no store's classifier. */
    public static boolean isTransientByDefault(Throwable exception) {
        Objects.requireNonNull(exception, "exception");
        return FailureGraph.any(exception, TransientFailures::classifyByDefault);
    }

    private static boolean classify(Throwable exception, Function<Throwable, Boolean>[] classifiers) {
        for (var classifier : classifiers) {
            var verdict = classifier.apply(exception);
            if (verdict != null) return verdict;
        }
        return classifyByDefault(exception);
    }

    private static boolean classifyByDefault(Throwable exception) {
        if (exception instanceof SQLException sql) {
            if (QUERY_CANCELED_SQL_STATE.equals(sql.getSQLState())) return true;
            return sql instanceof SQLTransientException || sql instanceof SQLRecoverableException;
        }
        if (exception instanceof TimeoutException) return true;
        if (exception instanceof FileNotFoundException
            || exception instanceof NoSuchFileException
            || exception instanceof NotDirectoryException) {
            return false;
        }
        return exception instanceof IOException;
    }
}
