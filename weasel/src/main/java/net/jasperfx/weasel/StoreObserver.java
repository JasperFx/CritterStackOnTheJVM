package net.jasperfx.weasel;

/**
 * Observes the write paths (#10): what metrics, tracing and logging need, with no Micrometer or OpenTelemetry
 * dependency in the core. Every argument is a primitive, an enum, or an object that already exists (the failure), so
 * a callback allocates nothing, and with the default {@link #NONE} every call is a no-op the JIT removes.
 *
 * <p>Mirrors Weasel's {@code IOperationBatchListener} (before, success and failure of each command, every member a
 * no-op default) and Marten's {@code IMartenSessionLogger} ({@code OnBeforeExecute}, {@code LogFailure},
 * {@code RecordSavedChanges}), reduced to values: never a parameter, and the command text only in {@link #executing},
 * where it is the string the driver is about to receive.
 *
 * <p>Order for one command: {@link #commandStarted}; per attempt {@link #phaseStarted} for each phase, then
 * {@link #flushed} once its writes were all sent, or {@link #attemptFailed}; finally exactly one of
 * {@link #committed}, {@link #commandHandedOver} or {@link #commandFailed}, whatever was thrown, an {@link Error}
 * included. Under a strategy that does not own the transaction a command that returns is handed over, and
 * {@link #committed} comes on top of that after the owner's commit, and not at all after its rollback.
 *
 * <p>Implement only what you need: every method has a no-op default. An observer runs on the command's thread, inside
 * the attempt: keep it short, and never throw, except to inject a fault in a test (a throw fails the attempt in the
 * phase BEFORE the one being reported, which is how the fault matrices fail an attempt right before its commit).
 *
 * <p>Binary compatibility: later callbacks are new default methods, never new parameters on these.
 */
public interface StoreObserver {
    /** Observes nothing. The default everywhere. */
    StoreObserver NONE = new StoreObserver() { };

    /**
     * The observer for the store named {@code storeName}, asked once when a store is built (#32). Several stores in
     * one application each get their own name, and an observer that reports per store (a metric tag, a log field)
     * returns one bound to it here; every callback of that store then goes to the bound observer, so the name is
     * carried without a parameter, or an allocation, on each call. By default the same observer serves every store.
     */
    default StoreObserver forStore(String storeName) {
        return this;
    }

    /** A command or unit of work is about to make its first attempt. */
    default void commandStarted(CommandKind kind) { }

    /** An attempt entered {@code phase} (1-based {@code attempt}); reported by the {@link TransactionStrategy}. */
    default void phaseStarted(Phase phase, int attempt) { }

    /**
     * A composite statement is about to be sent: one call per round trip, for a read and a write alike, and again
     * on every attempt. {@code sql} is the text the driver receives, with a {@code ?} for every value: it never holds
     * a bound value (issue #1), so it can be written to a log or a test's output as it is. The string already
     * exists, so the call allocates nothing. What a test logger is built on (#35).
     */
    default void executing(String sql) { }

    /** Every write of the attempt was sent and accepted: {@code pages} round trips carrying {@code operations}. */
    default void flushed(CommandKind kind, int pages, int operations) { }

    /** An attempt failed, classified as {@code outcome}; the command may still be re-run. */
    default void attemptFailed(CommandKind kind, int attempt, Outcome outcome, Throwable failure) { }

    /** The command committed after {@code attempts} attempts, {@code elapsedNanos} after {@link #commandStarted}. */
    default void committed(CommandKind kind, int attempts, long elapsedNanos) { }

    /** The command failed for good after {@code attempts} attempts; {@code failure} is what the caller receives. */
    default void commandFailed(CommandKind kind, int attempts, Outcome outcome, Throwable failure) { }

    /**
     * The command returned to its caller in a transaction somebody else owns and has yet to end (#15): a framework's
     * ({@code JoinedTransactions}) or a connection of the caller's ({@link CallerOwnedTransaction}). Called on the
     * command's thread, whether or not the command wrote anything, {@code elapsedNanos} after
     * {@link #commandStarted}. {@link #committed} follows if the owner commits, on whichever thread does that. Never
     * called for a command whose own transaction committed: that is {@link #committed} alone.
     */
    default void commandHandedOver(CommandKind kind, int attempts, long elapsedNanos) { }

    /**
     * A fetch for writing read its stream (#15): what Marten's histogram
     * {@code marten.fetch_for_writing.events_replayed} records. Called once per stream fetched, after its round trip and once
     * the version it expected was found, before the events are applied; not for a fetch that failed there. It is not
     * part of a command's order: a fetch usually precedes the save. {@code plan} is Marten's name of the fetch plan,
     * a constant: {@code Live} (the stream's events were read: all of them,
     * or those after the version of an aggregate the write cache held) or {@code Inline} (the stored snapshot was
     * loaded, so {@code eventsReplayed} is 0).
     */
    default void fetchedForWriting(Class<?> aggregateType, String plan, int eventsReplayed) { }

    /**
     * The background reservation of a HiLo sequence's next block failed (#38). It is not part of any command and
     * the failure is handled: the thread that next needs a block reserves it itself. Called on the reservation's
     * own thread, once per failure; {@code sequenceName} is the name the sequence is stored under, which is
     * configuration (a class's short name or a configured name), and {@code failure} is what the driver or the pool
     * threw: nothing bound from a document.
     */
    default void sequencePrefetchFailed(String sequenceName, Throwable failure) { }

    /**
     * A migration of this store replaced the event append function it found in another form (#43): another store
     * with different event settings shares the schema, or this store's own event settings changed. Nothing failed.
     * A store that still calls the form found fails its appends on the server from now on, until it migrates the
     * function back, so two stores with different event settings on one schema show up here on every start of
     * either. Called once per migration that replaced the function, on the migrating thread (an apply of the
     * configured changes, or the first use of the event storage). {@code found} and {@code expected} are the
     * functions' parameter lists as the catalog prints them, several forms found separated by {@code "; "}:
     * schema text, never data.
     */
    default void eventAppendFunctionReplaced(String found, String expected) { }

    /**
     * The tombstones of a failed save were not written (#43): the background write failed on each of its attempts,
     * or the store was closed before it could start. It is not part of any command and the failure is handled:
     * nothing else fails, and the sequence numbers the save drew stay unfilled, which a reader of the events in
     * sequence order steps over once it has waited for them. Called once per failed save, on the thread that gave
     * up; {@code tombstones} is how many were to be written, and {@code failure} is what the driver, the pool or
     * the store threw: nothing bound from an event.
     */
    default void tombstoneWriteFailed(int tombstones, Throwable failure) { }

    /**
     * Sequence numbers a save drew for its events stay unfilled: no event holds them and no tombstone will (#43, #54).
     * The save, or one attempt at it, was rolled back, and its numbers were not. That is so in two cases. The store
     * never read the numbers: the database refused a statement behind the append on a connection that does not unwrap
     * to the driver's, or the append itself after it had drawn, or the connection was lost. Or the retry rules replaced
     * the attempt, and a later one stored the events under other numbers. A reader of the events in sequence order (an
     * async daemon) steps over such a hole once it has waited for it. Called on the thread that saved, once for the
     * save's failure, before its exception reaches the caller, and once for each attempt that was replaced, when the
     * save has ended either way; so a save that was stored may call it. {@code events} is how many events may have
     * drawn a number, never fewer than are unfilled, and {@code sqlState} the SQLSTATE the database or the driver
     * gave, or null when it gave none: nothing bound from an event.
     */
    default void eventSequencesUnfilled(int events, String sqlState) { }
}
