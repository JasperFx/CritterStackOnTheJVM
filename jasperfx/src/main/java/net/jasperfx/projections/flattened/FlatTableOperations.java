package net.jasperfx.projections.flattened;

/**
 * What a store's session implements to take the writes of a flat table projection into its unit of work. The
 * store's own session type is one; a session that is not cannot run a flat table projection.
 */
public interface FlatTableOperations {
    /**
     * Queues the statement one event of {@code eventType} gives against the table, to be sent with the rest of the
     * session's work. The event type says which handler of the projection gave it: two event types of one simple
     * name have one function name.
     */
    void queueFlatTableStatement(FlatTable table, Class<?> eventType, FlatTableStatement statement);
}
