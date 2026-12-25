package net.jasperfx.marten.events

import net.jasperfx.events.EventAppendMode
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.OneOffConfigurationsContext

/**
 * A test class that runs once per append mode (#43), as Marten's theories over `EventAppendMode` do: the tests are
 * in an abstract class, and each leaf names a schema of its own and the mode, with or without
 * `useExclusiveLockOnConcurrentAppends`. Every store a test builds has the leaf's settings ahead of its own.
 *
 * The leaf of the JVM's default mode (`QuickWithServerTimestamps`) keeps the name and the schema the class had
 * before the `Quick` mode existed; the `Quick` leaf has `Quick` before the name and `_quick` after the schema.
 * Marten's `Rich` rows have no leaf: there is no rich append on the JVM.
 */
abstract class AppendModeContext protected constructor(
    schemaName: String,
    protected val appendMode: EventAppendMode,
    protected val exclusiveLock: Boolean = false,
) : OneOffConfigurationsContext(schemaName) {
    /** True under the `Quick` mode: the server stamps an append, and a start is the stream's row and an insert per event. */
    protected val quick: Boolean get() = appendMode == EventAppendMode.QUICK

    override fun configureEveryStore(options: StoreOptions.Builder) {
        options.events { it.appendMode(appendMode).useExclusiveLockOnConcurrentAppends(exclusiveLock) }
    }

    /**
     * The leaf's settings on a store a test builds itself, over a data source of its own. Two stores on one schema
     * hold the same mode and the same lock, or each one's migration replaces the other's append function.
     */
    protected fun inThisMode(options: StoreOptions.Builder): StoreOptions.Builder = options.also(::configureEveryStore)
}
