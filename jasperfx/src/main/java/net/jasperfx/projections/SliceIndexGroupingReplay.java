package net.jasperfx.projections;

/** What a replay from the slice index does about a custom grouper. JasperFx's {@code SliceIndexGroupingReplay}. */
public enum SliceIndexGroupingReplay {
    /** The identities are the ones the index recorded when the events were first grouped. The default. */
    AS_RECORDED,
    /** The grouper is run again over the events the index names. */
    RERUN_GROUPING
}
