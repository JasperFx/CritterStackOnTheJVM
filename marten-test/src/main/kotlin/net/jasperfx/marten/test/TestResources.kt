package net.jasperfx.marten.test

/**
 * What a test opened and must close: stores, sessions, anything [AutoCloseable]. Marten.Testing's
 * `DisposableTracker`. [closeAll] closes each item once, the last one added first, goes on past an item that fails
 * to close, and then throws the first failure with the others suppressed on it. Safe to use from several threads.
 */
class TestResources : AutoCloseable {
    private val items = ArrayList<AutoCloseable>()

    /** Track [resource] and return it. A null is ignored; an item already tracked is not added twice. */
    fun <T : AutoCloseable?> add(resource: T): T {
        if (resource != null) synchronized(items) { if (items.none { it === resource }) items.add(resource) }
        return resource
    }

    /** Stop tracking [resource]: the caller closes it. True when it was tracked. */
    fun remove(resource: AutoCloseable?): Boolean = synchronized(items) { items.removeIf { it === resource } }

    /** How many items are tracked and not yet closed. */
    val size: Int get() = synchronized(items) { items.size }

    /** Close everything tracked, each once. Calling it again closes only what was added since. */
    fun closeAll() {
        val closing = synchronized(items) { ArrayList(items).also { items.clear() } }
        var first: Throwable? = null
        for (i in closing.indices.reversed()) {
            try {
                closing[i].close()
            } catch (e: Throwable) {
                if (first == null) first = e else first.addSuppressed(e)
            }
        }
        if (first != null) throw first
    }

    override fun close() = closeAll()
}
