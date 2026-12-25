package net.jasperfx.events.daemon;

/**
 * What kind of failure stopped or paused a projection or subscription shard: JasperFx's {@code ShardFailureCategory},
 * with its values in its order. The store's read failures name their own category through
 * {@link EventFailureContext}; the daemon that reports them is a later node.
 */
public enum ShardFailureCategory {
    /** Projection or subscription code threw while applying an event. */
    APPLY_EVENT,
    /** The store could not deserialize a stored event's body. */
    EVENT_SERIALIZATION,
    /** A stored event names a type this process has not registered: usually a deployment gap, not bad data. */
    UNKNOWN_EVENT_TYPE,
    /** The shard's progression row moved underneath it. */
    PROGRESSION_OUT_OF_ORDER,
    /** Anything else: no single event can be blamed. */
    OTHER,
    /** The shard paused instead of parking one more failing identity. */
    PARKED_LIMIT_REACHED
}
