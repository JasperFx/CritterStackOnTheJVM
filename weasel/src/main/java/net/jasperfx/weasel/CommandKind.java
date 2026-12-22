package net.jasperfx.weasel;

/** What a {@link StoreObserver} callback is about. */
public enum CommandKind {
    /** A unit of work executed by {@link BatchExecutor}: built once, its pages replayed per attempt. */
    UnitOfWork,
    /** A command handled by a pipeline (marten's aggregate handler workflow): load, decide, append, re-run whole. */
    Command,
}
