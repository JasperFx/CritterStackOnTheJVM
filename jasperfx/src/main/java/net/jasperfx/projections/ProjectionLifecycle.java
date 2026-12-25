package net.jasperfx.projections;

/** When a projection runs: JasperFx's {@code ProjectionLifecycle}. */
public enum ProjectionLifecycle {
    /** In the transaction that appends the events: the document is written in the same commit. */
    INLINE,
    /** After the commit, by a background process. */
    ASYNC,
    /** Only when asked: the events are read and applied at the call, and nothing is stored. */
    LIVE
}
