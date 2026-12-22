package net.jasperfx.weasel;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Where a unit of work's connection and transaction come from (#10). The executors ({@link BatchExecutor},
 * {@link BatchedQuery}) and marten's command pipeline run every attempt through one of these instead of opening a
 * connection themselves, so a framework integration supplies a strategy and nothing else.
 *
 * <p>The three modes of spike 2 ({@code docs/spikes/02-transaction-ownership/FINDINGS.md}) are implementations:
 * <ul>
 *   <li>A, owned: {@link OwnedTransactions}, the default. A pool checkout per attempt, autocommit off, commit and
 *       rollback by the library, so a failed attempt can be re-run on a fresh connection and transaction. Marten's
 *       {@code AutoClosingLifetime}.</li>
 *   <li>B, spring-started: {@code SpringStartedTransactions} in {@code critterstack-spring}. The strategy starts the
 *       framework's transaction, so other framework-managed writes join it, and still owns its outcome.</li>
 *   <li>C, joined: {@code JoinedTransactions} in {@code critterstack-spring}, and {@link CallerOwnedTransaction} for a
 *       plain JDBC connection. The caller owns the transaction: one attempt, never committed, rolled back or re-run by
 *       the library. Marten's {@code ExternalTransaction} and {@code AmbientTransactionLifetime}.</li>
 * </ul>
 *
 * <p>Phases: a strategy sets {@link AttemptContext#phase} as it goes ({@link Phase#Acquire} before asking for a
 * connection, {@link Phase#Begin}, {@link Phase#Execute} before running the work, {@link Phase#Commit} immediately
 * before the real COMMIT, {@link Phase#AfterCommit} after it). The write retry classifier needs the call site, not
 * just the exception, so a strategy that owns its transaction must keep the phase accurate; one that does not own it
 * is never re-run and need only set {@link Phase#Execute}. Report each phase to
 * {@code ctx.observer.phaseStarted(phase, attempt)} as it is entered.
 *
 * <p>Binary compatibility: this interface is published. Later capabilities are new default methods, never new
 * parameters on these.
 */
public interface TransactionStrategy {
    /**
     * Run {@code work} in a transaction and return its result. When this strategy {@linkplain #ownsTransaction() owns
     * the transaction}, returning means the transaction COMMITTED; an exception means it did not, or that the outcome is
     * unknown ({@link Phase#Commit}). Roll back on failure before the commit; never on failure after it.
     *
     * @param ctx     the attempt's state: set its phase, run its after-commit actions after the commit
     * @param attempt 1-based
     */
    <R> R inTransaction(AttemptContext ctx, int attempt, ConnectionWork<R> work) throws SQLException;

    /**
     * Run read-only {@code work} without starting a transaction of the library's own. Owned: a pooled connection in
     * autocommit, so a read is one round trip with no BEGIN or COMMIT. Joined: the caller's transaction's connection,
     * when one is active, so the read sees that transaction's own uncommitted writes.
     *
     * @param attempt 1-based; reads are re-run only while this strategy owns the transaction
     */
    <R> R read(int attempt, ConnectionWork<R> work) throws SQLException;

    /**
     * Run {@code action} once after the REAL commit of the current transaction, never after a rollback. A strategy that
     * owns the transaction may queue it on {@link AttemptContext#afterCommitActions}; one that joins a framework's
     * transaction registers it with the framework.
     */
    void afterCommit(AttemptContext ctx, Runnable action);

    /**
     * False when someone else owns the transaction (joined, caller-owned): then a failed attempt is never re-run,
     * because the transaction cannot be replaced, and returning from {@link #inTransaction} does not mean committed.
     * Marten's {@code SessionOptions.OwnsTransactionLifecycle}.
     */
    boolean ownsTransaction();

    /** Convenience for a strategy's {@code read}: a connection the strategy opened for a read, in autocommit. */
    static void autocommit(Connection connection) throws SQLException {
        if (!connection.getAutoCommit()) connection.setAutoCommit(true);
    }
}
