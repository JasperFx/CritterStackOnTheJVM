package net.jasperfx.events.daemon;

/** What a shard does with an event it cannot process. JasperFx's {@code ProjectionErrorAction}. */
public enum ProjectionErrorAction {
    /** Stop the shard at the failing event until somebody starts it again. */
    PAUSE,
    /** Record the event as a dead letter and go on past it. */
    SKIP,
    /** Set the one identity the event belongs to aside, with its later events, and go on with the others. */
    PARK
}
