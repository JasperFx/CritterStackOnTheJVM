package net.jasperfx.events.daemon;

import java.nio.channels.ClosedChannelException;
import java.sql.SQLException;
import java.util.concurrent.CancellationException;

/**
 * Whether a failure is what stopping a shard looks like from the inside. JasperFx's
 * {@code CancellationExceptions}, with the JVM's forms of a cancellation: an interrupt, a cancelled task, a
 * channel closed under a call (.NET's {@code ObjectDisposedException} of a connection torn down), and a database
 * error whose SQLSTATE says the statement was cancelled (57014) or the connection went away (class 08), which is
 * what a JDBC driver reports for a connection closed under a statement.
 *
 * <p>.NET's {@code AggregateException} is cancellation-like when every failure in it is. The JVM carries several
 * failures as one exception with the others suppressed on it: an exception with no cause and suppressed
 * exceptions is read as such a carrier, and is cancellation-like when every suppressed one is.
 */
public final class CancellationExceptions {
    private CancellationExceptions() {
    }

    public static boolean isCancellationLike(Throwable exception) {
        return isCancellationLike(exception, 0);
    }

    private static boolean isCancellationLike(Throwable exception, int depth) {
        if (depth > FailureGraph.MAX_DEPTH) return false;

        if (exception instanceof InterruptedException
            || exception instanceof CancellationException
            || exception instanceof ClosedChannelException) {
            return true;
        }

        if (exception instanceof SQLException sql && isCancellationSqlState(sql.getSQLState())) return true;

        var cause = exception.getCause();
        if (cause == null || cause == exception) {
            var suppressed = exception.getSuppressed();
            if (suppressed.length == 0) return false;
            for (var one : suppressed) {
                if (!isCancellationLike(one, depth + 1)) return false;
            }
            return true;
        }

        return isCancellationLike(cause, depth + 1);
    }

    private static boolean isCancellationSqlState(String sqlState) {
        // 57014 = query_canceled; class 08 = connection exceptions
        return sqlState != null && (sqlState.equals("57014") || sqlState.startsWith("08"));
    }
}
