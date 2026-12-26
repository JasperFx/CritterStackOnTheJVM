package net.jasperfx.events.daemon;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.util.Comparator;
import java.util.UUID;

/**
 * Why a shard paused or stopped, as a plain value an outside supervisor can act on. JasperFx's
 * {@code ShardFailure}: the category, the failing event when one can be blamed, and the exception's text.
 *
 * @param category          what kind of failure it is
 * @param exceptionType     the class of the exception the shard caught
 * @param rootExceptionType the class of the innermost cause, the one an operator searches for
 * @param message           the caught exception's message
 * @param detail            the full text of the exception with its causes
 * @param event             the event to blame, or null
 * @param occurredAt        when the shard saw the failure
 * @param deadLetterEventId the dead letter recorded for the same failure, or null
 * @param isTransient       whether the failure may pass by itself
 */
public record ShardFailure(
    ShardFailureCategory category,
    String exceptionType,
    String rootExceptionType,
    String message,
    String detail,
    EventFailureDetails event,
    Instant occurredAt,
    UUID deadLetterEventId,
    boolean isTransient) {

    /** Classifies a failure with the built-in rules alone. */
    public static ShardFailure of(Throwable exception, Instant occurredAt) {
        return of(exception, occurredAt, false);
    }

    /** Classifies a failure with the built-in rules alone, for a shard that was or was not being stopped. */
    public static ShardFailure of(Throwable exception, Instant occurredAt, boolean shardWasStopping) {
        return of(exception, occurredAt, shardWasStopping, null, null);
    }

    /**
     * Classifies a failure with the store's classifiers. Either may be null, which leaves the built-in rule for
     * that question.
     */
    public static ShardFailure of(
        Throwable exception, Instant occurredAt, boolean shardWasStopping,
        TransientFailures transientFailures, ProgressionConflicts progressionConflicts) {
        var context = findEventFailure(exception, 0);

        ShardFailureCategory category;
        if (context != null) {
            category = context.category();
        } else {
            boolean conflict = progressionConflicts != null
                ? progressionConflicts.isProgressionConflict(exception)
                : ProgressionConflicts.isProgressionConflictByDefault(exception);
            category = conflict ? ShardFailureCategory.PROGRESSION_OUT_OF_ORDER : ShardFailureCategory.OTHER;
        }

        boolean isTransient;
        if (shardWasStopping && CancellationExceptions.isCancellationLike(exception)) {
            isTransient = false;
        } else {
            isTransient = transientFailures != null
                ? transientFailures.isTransient(exception)
                : TransientFailures.isTransientByDefault(exception);
        }

        return new ShardFailure(category, nameOf(exception.getClass()), nameOf(rootOf(exception).getClass()),
            exception.getMessage(), textOf(exception), context == null ? null : EventFailureDetails.from(context),
            occurredAt, null, isTransient);
    }

    /** A copy naming the dead letter recorded for the same failure. */
    public ShardFailure withDeadLetterEventId(UUID deadLetterEventId) {
        return new ShardFailure(category, exceptionType, rootExceptionType, message, detail, event, occurredAt,
            deadLetterEventId, isTransient);
    }

    // Several apply failures in one batch arrive as one exception with the others suppressed. The first one
    // by sequence wins: the shard stops at the earliest failing event, and the full text of all is in detail.
    private static EventFailureContext findEventFailure(Throwable exception, int depth) {
        if (exception == null || depth > FailureGraph.MAX_DEPTH) return null;

        EventFailureContext best = exception instanceof EventFailureContext context ? context : null;
        if (best != null && exception.getSuppressed().length == 0) return best;

        for (var suppressed : exception.getSuppressed()) {
            var found = findEventFailure(suppressed, depth + 1);
            if (found != null && (best == null || found.sequence() < best.sequence())) best = found;
        }
        if (best != null) return best;

        var cause = exception.getCause();
        return cause == null || cause == exception ? null : findEventFailure(cause, depth + 1);
    }

    private static Throwable rootOf(Throwable exception) {
        int depth = 0;
        while (depth++ <= FailureGraph.MAX_DEPTH) {
            var cause = exception.getCause();
            if (cause == null || cause == exception) {
                // the representative of several failures is the one findEventFailure would have reported
                var suppressed = exception.getSuppressed();
                if (suppressed.length == 0 || exception instanceof EventFailureContext) return exception;
                exception = java.util.Arrays.stream(suppressed)
                    .min(Comparator.comparingLong(ShardFailure::sequenceOf))
                    .orElseThrow();
                continue;
            }
            exception = cause;
        }
        return exception;
    }

    private static long sequenceOf(Throwable exception) {
        var found = findEventFailure(exception, 0);
        return found == null ? Long.MAX_VALUE : found.sequence();
    }

    private static String nameOf(Class<?> type) {
        var canonical = type.getCanonicalName();
        return canonical != null ? canonical : type.getName();
    }

    private static String textOf(Throwable exception) {
        var writer = new StringWriter();
        exception.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }

    @Override
    public String toString() {
        return event == null ? category + ": " + message : category + " on " + event + ": " + message;
    }
}
