package net.jasperfx.events.daemon;

import java.util.function.Predicate;

/**
 * Walks an exception with its causes and its suppressed exceptions, no deeper than .NET's classifiers walk an
 * exception with its inner exceptions. Where .NET has an {@code AggregateException} of several failures, the
 * JVM has one exception with the others suppressed, so both are read.
 */
final class FailureGraph {
    static final int MAX_DEPTH = 32;

    private FailureGraph() {
    }

    static boolean any(Throwable exception, Predicate<Throwable> matches) {
        return any(exception, matches, 0);
    }

    private static boolean any(Throwable exception, Predicate<Throwable> matches, int depth) {
        if (depth > MAX_DEPTH) return false;
        if (matches.test(exception)) return true;

        for (var suppressed : exception.getSuppressed()) {
            if (any(suppressed, matches, depth + 1)) return true;
        }

        var cause = exception.getCause();
        return cause != null && cause != exception && any(cause, matches, depth + 1);
    }
}
