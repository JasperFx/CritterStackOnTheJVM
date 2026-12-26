package net.jasperfx.events.daemon;

/** How a shard is being run. JasperFx's {@code ShardExecutionMode}, in its order. */
public enum ShardExecutionMode {
    /** Following the high-water mark as events arrive. */
    CONTINUOUS,
    /** Replaying the store from a floor to a ceiling. */
    REBUILD,
    /** Running up to the high-water mark once and stopping there. */
    CATCH_UP
}
