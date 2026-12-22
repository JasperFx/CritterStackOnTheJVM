package net.jasperfx.weasel;

import javax.sql.DataSource;

/**
 * Detects a transaction some framework has bound to the current thread for a DataSource (#10, spike 2 Q6). An owned
 * transaction ({@link OwnedTransactions}) started inside one would run on a SECOND connection and commit independently
 * of the caller's transaction, silently, so by default it fails fast with {@link AmbientTransactionException}.
 *
 * <p>{@link AmbientSpring} is the Spring implementation. It lives in the core, found reflectively with no Spring
 * dependency, so an application that uses Spring's transactions without this project's Spring module is still
 * protected. A JTA implementation is deferred with the Quarkus work.
 */
@FunctionalInterface
public interface AmbientTransactionDetector {
    /** True when a transaction is active on this thread and bound to {@code dataSource}. Must not allocate. */
    boolean transactionBoundTo(DataSource dataSource);

    /** Detects nothing: the guard is off, as with {@code allowAmbientTransaction}. */
    AmbientTransactionDetector NONE = dataSource -> false;

    /** The detector used when none is configured: Spring's, which detects nothing when Spring is absent. */
    static AmbientTransactionDetector defaultDetector() {
        return AmbientSpring.INSTANCE;
    }
}
