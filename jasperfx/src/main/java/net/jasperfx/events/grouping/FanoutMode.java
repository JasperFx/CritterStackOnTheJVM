package net.jasperfx.events.grouping;

/** When a fan-out rule runs: over the page before its events are grouped, or over each slice afterwards. */
public enum FanoutMode {
    BEFORE_GROUPING,
    AFTER_GROUPING
}
