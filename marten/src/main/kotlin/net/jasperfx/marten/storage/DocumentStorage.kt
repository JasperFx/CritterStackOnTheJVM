package net.jasperfx.marten.storage

import net.jasperfx.internal.ClassLookup
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.StorageOperation

/**
 * What a session needs from the storage of one document type: Marten's `IDocumentStorage<T>`, cut down to what
 * sessions use today (#33). The thin document mapping (`snapshot-documents`) implements it; until then a store has no
 * storage of its own, and the session tests register one for a test table.
 *
 * Rules for an implementation:
 * - It belongs to one store: it holds that store's schema-qualified names and serializer, and nothing static.
 * - An id is the value `load` takes and [identity] returns, and the two must be equal by `equals` (a `UUID`, a
 *   `String`, a boxed number): it is the identity map's key.
 * - [upsert] serializes the document when the operation writes its command, not when it is created, so a document
 *   changed between `store` and `saveChanges` is written as it is at the save. Writing the command twice must give
 *   the same command (a session whose save failed writes it again).
 * - Every handler and operation takes the tenant id of the session that asked. A single-tenanted storage ignores it.
 */
internal interface DocumentStorage<T : Any> {
    val documentType: Class<T>

    /**
     * The key `MartenDatabase.ensureStorage` takes for this storage's schema objects, checked the first time the
     * storage is asked for. Null when nothing needs to be checked.
     */
    val featureType: Class<*>?

    /** The document's id. */
    fun identity(document: T): Any

    /** One statement that reads the document with [id], or null. */
    fun loadHandler(id: Any, tenantId: String): QueryHandler<T>

    /** One statement that reads the documents with [ids]; an id with no document is left out. */
    fun loadManyHandler(ids: Collection<Any>, tenantId: String): QueryHandler<List<T>>

    /** The operation that inserts or replaces [document]. */
    fun upsert(document: T, tenantId: String): StorageOperation
}

/**
 * The document storages of one store, by document type: Marten's `StorageFeatures` / `ProviderGraph`, read on every
 * load and written once per type, so a [ClassLookup] (#27). Owned by the store.
 */
internal class DocumentStorageRegistry(private val database: MartenDatabase) {
    private val storages = ClassLookup<DocumentStorage<*>>()

    /** Register [storage] for its document type, replacing any earlier one. */
    fun register(storage: DocumentStorage<*>) {
        storages.put(storage.documentType, storage)
    }

    /** The storage for [type], or null when the store has none. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> find(type: Class<T>): DocumentStorage<T>? = storages.get(type) as DocumentStorage<T>?

    /**
     * The storage for [type], with its schema objects checked (Marten's `EnsureStorageExists` on first use). Throws
     * when the store has no storage for the type.
     */
    fun <T : Any> storageFor(type: Class<T>): DocumentStorage<T> {
        val storage = find(type) ?: throw IllegalArgumentException(
            "This store has no document storage for ${type.name}. Document mapping is not part of the store yet.")
        storage.featureType?.let(database::ensureStorage)
        return storage
    }
}
