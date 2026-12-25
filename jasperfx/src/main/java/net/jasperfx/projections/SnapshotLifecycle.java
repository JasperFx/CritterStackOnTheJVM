package net.jasperfx.projections;

/** When a snapshot of a self-aggregating type is written: JasperFx's {@code SnapshotLifecycle}. */
public enum SnapshotLifecycle {
    /** In the transaction that appends the events. */
    INLINE,
    /** After the commit, by a background process. */
    ASYNC
}
