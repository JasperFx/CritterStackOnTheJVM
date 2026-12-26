package net.jasperfx.events.daemon;

/** When a projection's runner slices a page: not at all, while the page is loaded, or when it is applied. */
public enum SliceBehavior {
    NONE,
    PREPROCESS,
    JUST_IN_TIME
}
