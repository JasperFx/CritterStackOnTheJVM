package net.jasperfx.events.daemon;

import java.util.Objects;
import java.util.function.Function;

/**
 * Whether a failure means another process moved the shard's progression. JasperFx's
 * {@code ProgressionConflicts}: {@link ProgressionProgressOutOfOrderException} always is one, and a store adds a
 * classifier for what its database raises when two copies of a shard race their first write.
 *
 * <p>As with {@link TransientFailures}, the classifiers belong to an instance the store owns, where .NET keeps
 * them in a static.
 */
public final class ProgressionConflicts {
    @SuppressWarnings("unchecked")
    private volatile Function<Throwable, Boolean>[] classifiers = new Function[0];
    private final Object locker = new Object();

    /**
     * Adds a classifier: true or false is its verdict on one exception, null means it does not know it. Adding
     * the same classifier twice adds it once.
     */
    @SuppressWarnings("unchecked")
    public ProgressionConflicts addClassifier(Function<Throwable, Boolean> classifier) {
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

    /** The number of classifiers added. */
    public int classifierCount() { return classifiers.length; }

    /** Whether the failure, or anything it wraps, is a progression conflict. */
    public boolean isProgressionConflict(Throwable exception) {
        Objects.requireNonNull(exception, "exception");
        var current = classifiers;
        return FailureGraph.any(exception, e -> classify(e, current));
    }

    /** The built-in rule alone: the shared out-of-order exception, anywhere in the failure. */
    public static boolean isProgressionConflictByDefault(Throwable exception) {
        Objects.requireNonNull(exception, "exception");
        return FailureGraph.any(exception, e -> e instanceof ProgressionProgressOutOfOrderException);
    }

    private static boolean classify(Throwable exception, Function<Throwable, Boolean>[] classifiers) {
        if (exception instanceof ProgressionProgressOutOfOrderException) return true;
        for (var classifier : classifiers) {
            var verdict = classifier.apply(exception);
            if (verdict != null) return verdict;
        }
        return false;
    }
}
