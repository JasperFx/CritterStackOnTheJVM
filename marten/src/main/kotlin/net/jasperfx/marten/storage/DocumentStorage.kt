package net.jasperfx.marten.storage

import net.jasperfx.internal.ClassLookup
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.StorageOperation
import java.util.UUID

/**
 * The Guid versions a session knows, by document type and id: Marten's `session.Versions`. A load of a document
 * stored with optimistic concurrency puts its version here, a write that went through puts the new one, and the next
 * write of that id expects it. One per session and tenant, since the same id is another document in another tenant.
 */
internal class VersionTracker {
    private var byType: HashMap<Class<*>, HashMap<Any, UUID>>? = null

    fun versionFor(type: Class<*>, id: Any): UUID? = byType?.get(type)?.get(id)

    fun store(type: Class<*>, id: Any, version: UUID) {
        (byType ?: HashMap<Class<*>, HashMap<Any, UUID>>().also { byType = it }).getOrPut(type) { HashMap() }[id] = version
    }

    fun clear(type: Class<*>, id: Any) { byType?.get(type)?.remove(id) }

    fun clearAll(type: Class<*>) { byType?.remove(type) }
}

/**
 * An operation with something to do once its transaction has committed: a write that puts the new version onto the
 * document and into the session's [VersionTracker]. Doing it when the statement answers would leave a document whose
 * save rolled back carrying a version that is not stored.
 */
internal interface AfterCommit {
    /** The transaction that carried this operation committed. Called once, by the session that queued it. */
    fun committed()
}

/** What a storage needs from the session that asks: Marten's `IStorageSession`, cut down to what the storage reads. */
internal interface StorageSession {
    /** The tenant of the session that asked. A single-tenanted storage ignores it. */
    val tenantId: String

    /** The Guid versions this session has loaded and written. */
    val versions: VersionTracker

    /** False when the session was opened with its optimistic concurrency checks off: its writes overwrite. */
    val checksConcurrency: Boolean
}

/**
 * What a session needs from the storage of one document type: Marten's `IDocumentStorage<T>`, cut down to what
 * sessions use today (#33). [MappedDocumentStorage] implements it for a mapped type (#34).
 *
 * Rules for an implementation:
 * - It belongs to one store: it holds that store's schema-qualified names and serializer, and nothing static.
 * - An id is the value `load` takes and [identity] returns, and the two must be equal by `equals` (a `UUID`, a
 *   `String`, a boxed number): it is the identity map's key.
 * - [upsert] serializes the document when the operation writes its command, not when it is created, so a document
 *   changed between `store` and `saveChanges` is written as it is at the save. Writing the command twice must give
 *   the same command (a session whose save failed writes it again). The version a write expects is read when the
 *   operation is created, as Marten reads it at `Store`.
 * - Every handler and operation takes the session that asked, for its tenant and the versions it knows.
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
    fun loadHandler(id: Any, session: StorageSession): QueryHandler<T>

    /** One statement that reads the documents with [ids]; an id with no document is left out. */
    fun loadManyHandler(ids: Collection<Any>, session: StorageSession): QueryHandler<List<T>>

    /**
     * The operation that inserts or replaces [document]: Marten's `Upsert`, or its `Overwrite` when the session
     * makes no concurrency checks. A versioned document is written under its guard: the Guid version the document
     * or the session holds, or the numeric revision the document carries (0 writes the next one).
     */
    fun upsert(document: T, session: StorageSession): StorageOperation

    /**
     * [upsert] at a numeric [revision]: 0 writes the next revision, anything else is written as given and only over
     * a lower stored one (the way a projected snapshot is written at its stream's version). A refused write fails
     * the save unless [ignoreConcurrencyViolation] is set. A storage without numeric revisions takes 0 only.
     */
    fun upsert(document: T, session: StorageSession, revision: Long, ignoreConcurrencyViolation: Boolean = false): StorageOperation {
        require(revision == 0L) { "${documentType.name} is not stored with numeric revisions" }
        return upsert(document, session)
    }

    /** [upsert] over the stored Guid version [expectedVersion] and no other: Marten's `UpdateExpectedVersion`. */
    fun upsert(document: T, session: StorageSession, expectedVersion: UUID): StorageOperation =
        throw IllegalArgumentException("${documentType.name} is not stored with optimistic concurrency, so there is no version to expect")

    /** The Guid version [session] knows for [document], or null: Marten's `VersionFor`. Reads nothing. */
    fun versionFor(document: T, session: StorageSession): UUID? = null

    /**
     * The document's id, assigned first when it is empty and the store may assign it: Marten's `AssignIdentity`.
     * Called by `store` and `insert` when the document is handed over, never at the save.
     */
    fun assignIdentity(document: T): Any = identity(document)

    /** The document's id for an `update`, which never assigns one: an empty id is refused. */
    fun requireIdentity(document: T): Any = identity(document)

    /**
     * An id a caller handed to a session, as the identity map keys it: the id member's own type. Refuses an id of
     * another type (`DocumentIdTypeMismatchException`).
     */
    fun identityKey(id: Any): Any = id

    /** The operation that inserts [document], and fails the save with a `DocumentAlreadyExistsException` when its id is stored. */
    fun insert(document: T, session: StorageSession): StorageOperation

    /** The operation that replaces [document], and fails the save with a `NonExistentDocumentException` when its id is not stored. */
    fun update(document: T, session: StorageSession): StorageOperation

    /** The operation that deletes the document with [id]. Deleting an id that is not stored does nothing. */
    fun delete(id: Any, session: StorageSession): StorageOperation

    /** One statement that says whether a document with [id] is stored. */
    fun existsHandler(id: Any, session: StorageSession): QueryHandler<Boolean>
}

/**
 * The document storages of one store, by document type: Marten's `StorageFeatures` / `ProviderGraph`, read on every
 * load and written once per type, so a [ClassLookup] (#27). Owned by the store.
 *
 * A type the application registered has its storage from the start. Any other type gets the default mapping the
 * first time it is used, as in Marten; nothing is found by scanning. Two types may not share a table.
 */
internal class DocumentStorageRegistry(private val database: MartenDatabase, private val serializer: StoreSerializer) {
    private val storages = ClassLookup<DocumentStorage<*>>()
    private val creation = Any()

    init {
        for (mapping in database.options.documentMappings) add(mapping)
    }

    /** Register [storage] for its document type, replacing any earlier one. For a storage that is not a mapping's. */
    fun register(storage: DocumentStorage<*>) {
        storages.put(storage.documentType, storage)
    }

    /** The storage for [type], or null when nothing has asked for it yet. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> find(type: Class<T>): DocumentStorage<T>? = storages.get(type) as DocumentStorage<T>?

    /** The mapping [type] is stored with: the registered one, or the default, made on first use. */
    fun <T : Any> mappingFor(type: Class<T>): DocumentMapping<T> {
        val storage = find(type) ?: create(type)
        return (storage as? MappedDocumentStorage<T>)?.mapping
            ?: throw IllegalArgumentException("${type.name} is stored by ${storage.javaClass.name}, which has no document mapping")
    }

    /**
     * The storage for [type], with its table checked (Marten's `EnsureStorageExists` on first use, under the store's
     * AutoCreate rule).
     */
    fun <T : Any> storageFor(type: Class<T>): DocumentStorage<T> {
        val storage = find(type) ?: create(type)
        storage.featureType?.let(database::ensureStorage)
        return storage
    }

    private fun <T : Any> create(type: Class<T>): DocumentStorage<T> = synchronized(creation) {
        find(type) ?: add(database.options.mappingForUnregistered(type))
    }

    private fun <T : Any> add(mapping: DocumentMapping<T>): DocumentStorage<T> {
        database.addDocument(mapping)
        val storage = MappedDocumentStorage(mapping, serializer)
        storages.put(mapping.documentType, storage)
        return storage
    }
}
