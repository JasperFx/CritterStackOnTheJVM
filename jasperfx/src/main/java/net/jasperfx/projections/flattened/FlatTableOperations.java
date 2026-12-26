package net.jasperfx.projections.flattened;

/**
 * What a store's session implements to take the writes of a flat table projection into its unit of work. The
 * store's own session type is one; a session that is not cannot run a flat table projection.
 */
public interface FlatTableOperations {
    /** Queues one statement against the table, to be sent with the rest of the session's work. */
    void queueFlatTableStatement(FlatTable table, FlatTableStatement statement);
}
