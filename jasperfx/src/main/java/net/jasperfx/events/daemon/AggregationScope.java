package net.jasperfx.events.daemon;

/** Whether a projected document is built from one stream or from the events of several. */
public enum AggregationScope {
    SINGLE_STREAM,
    MULTI_STREAM
}
