package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentStore

/**
 * Putting a store back to a known state between tests: Marten's `Advanced.ResetAllData()` and, for a host,
 * `ResetAllMartenDataAsync()`.
 *
 * Under Spring the store is a bean: `StoreData.resetAllData(SpringStores.documentStore(context), seed)`.
 */
object StoreData {
    /**
     * Delete every document and every event of [store], keeping its tables, then store each of [initialData] in
     * order.
     */
    @JvmStatic
    fun resetAllData(store: DocumentStore, vararg initialData: InitialData) = resetAllData(store, initialData.asList())

    /** [resetAllData] for a list of sets. */
    @JvmStatic
    fun resetAllData(store: DocumentStore, initialData: Collection<InitialData>) {
        val clean = store.advanced.clean
        clean.deleteAllDocuments()
        clean.deleteAllEventData()
        populate(store, initialData)
    }

    /** Store each of [initialData] in [store], in order, deleting nothing first. */
    @JvmStatic
    fun populate(store: DocumentStore, initialData: Collection<InitialData>) {
        for (set in initialData) set.populate(store)
    }
}
