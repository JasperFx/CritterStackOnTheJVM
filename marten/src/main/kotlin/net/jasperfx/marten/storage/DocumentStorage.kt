package net.jasperfx.marten.storage

import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.EventEnvelope
import net.jasperfx.internal.ClassLookup
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.DocumentMetadata
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.events.schema.EventTables
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.StorageOperation
import java.util.UUID

/**
 * The Guid versions a session knows, by document type and id: Marten's `session.Versions`. A load of a document
 * stored with optimistic concurrency puts its version here, a write that went through puts the new one, and the next
 * write of that id expects it. One per session and tenant, since the same id is another document in another tenant.
 */
internal class VersionTracker(
    private val shared: VersionTracker? = null,
    /** The types whose versions are kept in [shared]: those with no tenant, for the tracker of a nested session. */
    private val isShared: (Class<*>) -> Boolean = { false },
) {
    private var byType: HashMap<Class<*>, HashMap<Any, UUID>>? = null

    private fun of(type: Class<*>): VersionTracker = if (shared != null && isShared(type)) shared else this

    fun versionFor(type: Class<*>, id: Any): UUID? = of(type).byType?.get(type)?.get(id)

    fun store(type: Class<*>, id: Any, version: UUID) {
        val tracker = of(type)
        (tracker.byType ?: HashMap<Class<*>, HashMap<Any, UUID>>().also { tracker.byType = it }).getOrPut(type) { HashMap() }[id] = version
    }

    fun clear(type: Class<*>, id: Any) { of(type).byType?.get(type)?.remove(id) }

    fun clearAll(type: Class<*>) { of(type).byType?.remove(type) }

    /** Everything this tracker holds itself: the versions a nested session shares are the session's it came from. */
    fun clear() { byType = null }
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

    /** What a write puts into `correlation_id`, where the table has it. */
    val correlationId: String?

    /** What a write puts into `causation_id`, where the table has it. */
    val causationId: String?

    /** What a write puts into `last_modified_by`, where the table has it. */
    val lastModifiedBy: String?

    /** The session's headers; empty when it has none. */
    val headers: Map<String, Any?>

    /** [headers] as the `headers` column takes them, or null when the session has none. */
    fun headersJson(): String?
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

    /**
     * True when this storage's writes read the event tables: the snapshot of a single-stream projection, whose
     * revision is `mt_streams.version`. The event store's objects are then checked before this storage's own, so
     * that a store which creates its schema as it goes has `mt_streams` when a snapshot type is stored before any
     * event was appended. Marten 10.7.0 names no such dependency, and its first write of that kind fails (measured,
     * `interop/README.md`, finding 11).
     */
    val readsEventTables: Boolean get() = false

    /**
     * The type whose identity map and versions this storage's documents live in: [documentType], or, for a sub-class
     * of a hierarchy, the hierarchy's own type, since an id names one row of the shared table whatever its class.
     */
    val identityType: Class<*> get() = documentType

    /** Whether the table has a tenant in its key, so that one id is a document of each tenant. */
    val conjoined: Boolean get() = false

    /** The document's id. */
    fun identity(document: T): Any

    /** One statement that reads the document with [id], or null. */
    fun loadHandler(id: Any, session: StorageSession): QueryHandler<T>

    /** One statement that reads the documents with [ids]; an id with no document is left out. */
    fun loadManyHandler(ids: Collection<Any>, session: StorageSession): QueryHandler<List<T>>

    /**
     * `select <columns> from <table> as d`, with no filter at all: what a query by SQL puts in front of a
     * where-fragment (#41), as Marten does. [readSelected] reads its rows.
     */
    val selectAllSql: String

    /** The document of the row [rs] is on, a row of [selectAllSql]. */
    fun readSelected(rs: java.sql.ResultSet, session: StorageSession): T

    /**
     * The columns Marten's selector for this type reads, in its order: `id, data`, then the type column of a
     * hierarchy, the version of a versioned type and the metadata columns that have a member. What advanced SQL
     * must select for a document.
     */
    val selectorColumns: String

    /**
     * Whether the columns of [rs] from [first] (1-based) start with the id: false when the first of them is `json` or
     * `jsonb`, which is then the data. Fails, naming the columns a document is read from, when they fit neither list.
     */
    fun hasIdColumn(rs: java.sql.ResultSet, first: Int): Boolean

    /**
     * The document of the row [rs] is on, read from the columns that start at [first] (1-based): the
     * [selectorColumns], or with [withId] false the same without the id.
     */
    fun readColumns(rs: java.sql.ResultSet, first: Int, withId: Boolean, session: StorageSession): T

    /**
     * The document of one `row(…)` value, whose [fields] are the [selectorColumns] in the server's text output, or
     * the same without the id: one field fewer.
     */
    fun readFields(fields: List<String?>, session: StorageSession): T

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

    /**
     * The next id of this type's HiLo sequence, for a document constructed with its id (#38): what `nextId` and,
     * with [asInt], `nextIntId` answer. Refused by a storage whose id is not numeric, and with [asInt] by one whose
     * id is a `long`.
     */
    fun nextNumericId(asInt: Boolean): Long =
        throw IllegalArgumentException("${documentType.name} is stored by ${javaClass.name}, which draws no id from a sequence")

    /** The floor of this type's HiLo sequence is moved to [floor]: Marten's `ResetHiloSequenceFloor`. */
    fun resetHiloSequenceFloor(floor: Long): Unit =
        throw IllegalArgumentException("${documentType.name} is stored by ${javaClass.name}, which draws no id from a sequence")

    /** The document's id for an `update`, which never assigns one: an empty id is refused. */
    fun requireIdentity(document: T): Any = identity(document)

    /**
     * Give [document], the snapshot of a projection, the id of its stream: Marten's `SetIdentity`. A document whose
     * id member the store cannot write must hold that id already.
     */
    fun setIdentity(document: T, id: Any) {}

    /**
     * Put [version], the version of the last event applied, onto the member that holds a snapshot's version, if the
     * type has one: JasperFx's `TrySetVersion`.
     */
    fun applyStreamVersion(document: T, version: Long) {}

    /**
     * An id a caller handed to a session, as the identity map keys it: the id member's own type. Refuses an id of
     * another type (`DocumentIdTypeMismatchException`).
     */
    fun identityKey(id: Any): Any = id

    /**
     * A stream's `UUID` or `String` key as the id of the snapshot built from that stream: the value itself, or the
     * type the id member wraps it in (a strong-typed id). Refuses a stream id the member cannot hold, as [identityKey]
     * refuses an id of another type.
     */
    fun streamIdentityKey(streamId: Any): Any = identityKey(streamId)

    /** The operation that inserts [document], and fails the save with a `DocumentAlreadyExistsException` when its id is stored. */
    fun insert(document: T, session: StorageSession): StorageOperation

    /** The operation that replaces [document], and fails the save with a `NonExistentDocumentException` when its id is not stored. */
    fun update(document: T, session: StorageSession): StorageOperation

    /** The operation that deletes the document with [id]. Deleting an id that is not stored does nothing. */
    fun delete(id: Any, session: StorageSession): StorageOperation

    /**
     * The operation that removes the row with [id], on a soft-deleted type too: Marten's `HardDelete`. For a type
     * that is not soft-deleted it is [delete].
     */
    fun hardDelete(id: Any, session: StorageSession): StorageOperation = delete(id, session)

    /** The operation that brings a soft-deleted row back: Marten's `UnSoftDelete` by id. Only for a soft-deleted type. */
    fun unDelete(id: Any, session: StorageSession): StorageOperation =
        throw IllegalStateException("${documentType.name} is not soft-deleted, so there is no deleted row to bring back")

    /**
     * [document] is being deleted through `delete(document)`: a soft-deleted type marks the instance. Called when the
     * delete is queued, as Marten does.
     */
    fun deleting(document: T) {}

    /**
     * A patch of the document with [id], with no action yet (#39): Marten's `Patch<T>(id)`. The operation changes
     * the row with that id that the session may reach: its tenant's on a conjoined table, and only one that is not
     * soft-deleted. An id that is not stored is not an error.
     */
    fun patch(id: Any, session: StorageSession): DocumentPatch<T> = patchAs(documentType, id, session)

    /**
     * [patch] for a document of [type], this storage's own or a sub-class of its hierarchy: the paths are checked
     * against [type], and only a row holding a document of that class (or of one of its own sub-classes) is changed.
     */
    fun <S : T> patchAs(type: Class<S>, id: Any, session: StorageSession): DocumentPatch<S> =
        throw UnsupportedOperationException("${documentType.name} is stored by ${javaClass.name}, which does not patch documents")

    /**
     * What loads this type's documents through `COPY` (#40): Marten's `BulkLoader`. A sub-class answers its
     * hierarchy's, since they share a table.
     */
    fun bulkLoader(): DocumentBulkLoader<*> =
        throw UnsupportedOperationException("${documentType.name} is stored by ${javaClass.name}, which has no bulk insert")

    /** One statement that says whether a document with [id] is stored. */
    fun existsHandler(id: Any, session: StorageSession): QueryHandler<Boolean>

    /** One statement that reads what the table holds about the document with [id] beside its data, or null: Marten's `MetadataForAsync`. */
    fun metadataHandler(id: Any, session: StorageSession): QueryHandler<DocumentMetadata> =
        throw UnsupportedOperationException("${documentType.name} is stored by ${javaClass.name}, which keeps no document metadata")
}

/**
 * The storage of a sub-class in a document hierarchy (#37): Marten's `SubClassDocumentStorage`. Everything is the
 * hierarchy's own storage, [root], which reads the class of each row from `mt_doc_type`; a load through the sub-class
 * answers only for a document of that class, so the id of a sibling gives null.
 */
internal class SubClassDocumentStorage<T : R, R : Any>(override val documentType: Class<T>, val root: DocumentStorage<R>) : DocumentStorage<T> {
    override val featureType: Class<*>? get() = root.featureType
    override val readsEventTables: Boolean get() = root.readsEventTables
    override val identityType: Class<*> get() = root.identityType
    override val conjoined: Boolean get() = root.conjoined

    override fun identity(document: T): Any = root.identity(document)
    override fun assignIdentity(document: T): Any = root.assignIdentity(document)
    override fun nextNumericId(asInt: Boolean): Long = root.nextNumericId(asInt)
    override fun resetHiloSequenceFloor(floor: Long) = root.resetHiloSequenceFloor(floor)
    override fun requireIdentity(document: T): Any = root.requireIdentity(document)
    override fun setIdentity(document: T, id: Any) = root.setIdentity(document, id)
    override fun applyStreamVersion(document: T, version: Long) = root.applyStreamVersion(document, version)
    override fun identityKey(id: Any): Any = root.identityKey(id)
    override fun streamIdentityKey(streamId: Any): Any = root.streamIdentityKey(streamId)

    override fun loadHandler(id: Any, session: StorageSession): QueryHandler<T> {
        val inner = root.loadHandler(id, session)
        return object : QueryHandler<T> {
            override fun configureCommand(builder: net.jasperfx.weasel.CommandBuilder) = inner.configureCommand(builder)
            override fun handle(rs: java.sql.ResultSet, index: Int): T? = inner.handle(rs, index)?.let { if (documentType.isInstance(it)) documentType.cast(it) else null }
        }
    }

    override fun loadManyHandler(ids: Collection<Any>, session: StorageSession): QueryHandler<List<T>> {
        val inner = root.loadManyHandler(ids, session)
        return object : QueryHandler<List<T>> {
            override fun configureCommand(builder: net.jasperfx.weasel.CommandBuilder) = inner.configureCommand(builder)
            override fun handle(rs: java.sql.ResultSet, index: Int): List<T> {
                val all = inner.handle(rs, index) ?: return emptyList()
                val mine = ArrayList<T>(all.size)
                for (document in all) if (documentType.isInstance(document)) mine.add(documentType.cast(document))
                return mine
            }
        }
    }

    override val selectAllSql: String get() = root.selectAllSql
    override val selectorColumns: String get() = root.selectorColumns
    override fun readSelected(rs: java.sql.ResultSet, session: StorageSession): T = mine(root.readSelected(rs, session))
    override fun hasIdColumn(rs: java.sql.ResultSet, first: Int): Boolean = root.hasIdColumn(rs, first)
    override fun readColumns(rs: java.sql.ResultSet, first: Int, withId: Boolean, session: StorageSession): T =
        mine(root.readColumns(rs, first, withId, session))
    override fun readFields(fields: List<String?>, session: StorageSession): T = mine(root.readFields(fields, session))

    /**
     * A row a query by SQL returned for this class. Such a query has no filter of its own, so its SQL may match a
     * row of another class of the hierarchy, and that is not a [T].
     */
    private fun mine(document: R): T {
        if (documentType.isInstance(document)) return documentType.cast(document)
        throw ClassCastException(
            "The SQL returned a ${document.javaClass.name} where a ${documentType.name} was asked for. A query by SQL has no filter of " +
                "its own: both are stored in the table of ${root.documentType.name}, so add a condition on mt_doc_type, or ask for " +
                "${root.documentType.name}")
    }

    override fun upsert(document: T, session: StorageSession): StorageOperation = root.upsert(document, session)
    override fun upsert(document: T, session: StorageSession, revision: Long, ignoreConcurrencyViolation: Boolean): StorageOperation =
        root.upsert(document, session, revision, ignoreConcurrencyViolation)
    override fun upsert(document: T, session: StorageSession, expectedVersion: UUID): StorageOperation = root.upsert(document, session, expectedVersion)
    override fun versionFor(document: T, session: StorageSession): UUID? = root.versionFor(document, session)
    override fun insert(document: T, session: StorageSession): StorageOperation = root.insert(document, session)
    override fun update(document: T, session: StorageSession): StorageOperation = root.update(document, session)
    override fun unDelete(id: Any, session: StorageSession): StorageOperation = root.unDelete(id, session)
    override fun delete(id: Any, session: StorageSession): StorageOperation = root.delete(id, session)
    override fun hardDelete(id: Any, session: StorageSession): StorageOperation = root.hardDelete(id, session)
    override fun deleting(document: T) = root.deleting(document)
    override fun existsHandler(id: Any, session: StorageSession): QueryHandler<Boolean> = root.existsHandler(id, session)
    override fun bulkLoader(): DocumentBulkLoader<*> = root.bulkLoader()
    override fun <S : T> patchAs(type: Class<S>, id: Any, session: StorageSession): DocumentPatch<S> = root.patchAs(type, id, session)
    override fun metadataHandler(id: Any, session: StorageSession): QueryHandler<DocumentMetadata> = root.metadataHandler(id, session)
}

/**
 * The document storages of one store, by document type: Marten's `StorageFeatures` / `ProviderGraph`, read on every
 * load and written once per type, so a [ClassLookup] (#27). Owned by the store.
 *
 * A type the application registered has its storage from the start, and so has every sub-class of a registered
 * hierarchy ([SubClassDocumentStorage]). Any other type gets the default mapping the first time it is used, as in
 * Marten; nothing is found by scanning. Two types may not share a table, except through a hierarchy.
 */
internal class DocumentStorageRegistry(private val database: MartenDatabase, private val serializer: StoreSerializer) {
    private val storages = ClassLookup<DocumentStorage<*>>()
    private val creation = Any()

    /** How SQL reads a member of a stored document (#42): the store's serializer's names, the store's schema. */
    private val members = StoredMembers(serializer, database.options.databaseSchemaName, database.options.duplicatedFieldEnumStorage,
        database.options.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime, database.options.useNGramSearchWithUnaccent)

    // The types whose mappings are being added, outermost first, for a ring of foreign keys: Marten's building list.
    // Read and written under [creation] or by the constructor.
    private val building = ArrayList<Class<*>>(2)

    /** True once a document type of the store has a foreign key to another: a session then orders what it writes. */
    @Volatile var hasDocumentReferences: Boolean = false
        private set

    private val references = DocumentReferences { from, type, path -> referenceFor(from, type, path) }

    init {
        // a type another one's foreign key points at was added with it
        for (mapping in database.options.documentMappings) if (storages.get(mapping.documentType) == null) add(mapping)
    }

    /**
     * The mapping a foreign key of [from] on [memberPath] points at: Marten's `Storage.MappingFor(referenceType)`.
     * A type that is not a document type yet becomes one here, with its table, before [from]'s.
     */
    private fun referenceFor(from: DocumentMapping<*>, type: Class<*>, memberPath: String): DocumentMapping<*> = synchronized(creation) {
        from.subClasses.firstOrNull { it.documentType == type }?.let { subClassReference(from, type, memberPath, from.documentType) }
        val known = storages.get(type)
        if (known is SubClassDocumentStorage<*, *>) subClassReference(from, type, memberPath, known.identityType)
        if (known != null) return (known as? MappedDocumentStorage<*>)?.mapping ?: throw InvalidDocumentException(
            "${from.documentType.name} cannot have a foreign key on '$memberPath' to ${type.name}: it is stored by ${known.javaClass.name}, which has no document table") // sql-gate: an exception's message, not SQL
        // Marten's message
        if (type in building) throw InvalidDocumentException(
            "Cyclic dependency between documents detected. The types are: " + building.joinToString(", ") { it.name })
        val registered = database.options.documentMappings
        registered.firstOrNull { root -> root.subClasses.any { it.documentType == type } }?.let { subClassReference(from, type, memberPath, it.documentType) }
        @Suppress("UNCHECKED_CAST")
        val mapping = (registered.firstOrNull { it.documentType == type } ?: database.options.mappingForUnregistered(unclaimed(type as Class<Any>))) as DocumentMapping<Any>
        (add(mapping) as MappedDocumentStorage<*>).mapping
    }

    /**
     * A key to a class of a hierarchy. Marten 10.7.0 gives the sub-class a mapping and a table of its own for the
     * key to point at, and stores the sub-class's documents in the hierarchy's table, so the key refuses every write.
     */
    private fun subClassReference(from: DocumentMapping<*>, type: Class<*>, memberPath: String, root: Class<*>): Nothing = throw InvalidDocumentException(
        "${from.documentType.name} cannot have a foreign key on '$memberPath' to ${type.name}: that class is stored in the document hierarchy of " + // sql-gate: an exception's message, not SQL
            "${root.name}, in its table, and has no table of its own for a key to point at. Reference ${root.name}")

    /** The document types the foreign keys of [type]'s table point at: Marten's `GetTypeDependencies`, by table. */
    fun referencedTypes(type: Class<*>): List<Class<*>> = database.referencedTypes(type)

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
        if (storage is SubClassDocumentStorage<*, *>) throw IllegalArgumentException(
            "${type.name} is stored in the document hierarchy of ${storage.identityType.name} and has no mapping of its own: ask for that type's")
        return (storage as? MappedDocumentStorage<T>)?.mapping
            ?: throw IllegalArgumentException("${type.name} is stored by ${storage.javaClass.name}, which has no document mapping")
    }

    /** The mapping whose table holds [type]: its own, or its hierarchy's. */
    fun tableMappingFor(type: Class<*>): DocumentMapping<*> {
        val storage = find(type) ?: create(type)
        val root = if (storage is SubClassDocumentStorage<*, *>) storage.root else storage
        return (root as? MappedDocumentStorage<*>)?.mapping
            ?: throw IllegalArgumentException("${type.name} is stored by ${storage.javaClass.name}, which has no document mapping")
    }

    /**
     * The storage for [type] when it is a document type: one the store already maps, or one with an id member, which
     * gets the default mapping here (#41). Null for any other class: a shape read from JSON.
     */
    fun <T : Any> storageIfDocument(type: Class<T>): DocumentStorage<T>? {
        val known = find(type)
        if (known == null && !DocumentIdentity.hasIdMember(type)) return null
        return storageFor(type)
    }

    /**
     * Whether a document of [type] belongs to a tenant: its mapping is conjoined. A class no storage is made for yet
     * is one of the store's aggregates, which belong to a tenant where the events do.
     */
    fun belongsToTenant(type: Class<*>): Boolean = when (val storage = find(type)) {
        null -> database.options.events.tenancyStyle == TenancyStyle.CONJOINED
        else -> storage.conjoined
    }

    /** The type whose identity map and versions hold documents of [type]: the hierarchy's own type for a sub-class. */
    fun identityTypeOf(type: Class<*>): Class<*> = storages.get(type)?.identityType ?: type

    /**
     * The storage for [type], with its table checked (Marten's `EnsureStorageExists` on first use, under the store's
     * AutoCreate rule).
     */
    fun <T : Any> storageFor(type: Class<T>): DocumentStorage<T> {
        val storage = find(type) ?: create(type)
        if (storage.readsEventTables) database.ensureStorage(EventEnvelope::class.java)
        storage.featureType?.let(database::ensureStorage)
        return storage
    }

    private fun <T : Any> create(type: Class<T>): DocumentStorage<T> = synchronized(creation) {
        find(type) ?: add(database.options.mappingForUnregistered(unclaimed(type)))
    }

    /**
     * [type], unless it extends the type of a registered hierarchy that does not list it. Marten refuses to store
     * such a document through the hierarchy ("Unknown subclass type"); here the runtime class picks the storage, so
     * without this the document would silently get a table of its own.
     */
    private fun <T : Any> unclaimed(type: Class<T>): Class<T> {
        // the registered mappings too: one of them may not be added yet while another's foreign key is resolved
        val mappings = storages.values().mapNotNull { (it as? MappedDocumentStorage<*>)?.mapping } + database.options.documentMappings
        for (mapping in mappings) {
            if (mapping.isHierarchy && mapping.documentType != type && mapping.documentType.isAssignableFrom(type)) throw InvalidDocumentException(
                "Unknown subclass type ${type.name} for the document hierarchy of ${mapping.documentType.name}. Add it to the hierarchy " +
                    "(addSubClass), or register it as a document type of its own to give it its own table")
        }
        return type
    }

    private fun <T : Any> add(mapping: DocumentMapping<T>): DocumentStorage<T> {
        building.add(mapping.documentType)
        try {
            val feature = database.addDocument(mapping, members, references)
            val storage = MappedDocumentStorage(mapping, serializer, if (mapping.hasNumericId) database.sequences.sequenceFor(mapping) else null,
                database.options.databaseSchemaName, members,
                if (mapping.versionFromMatchingStream) EventTables.name(Identifier.of(database.options.events.databaseSchemaName), EventTables.STREAMS) else null)
            storages.put(mapping.documentType, storage)
            for (subClass in mapping.subClasses) addSubClass(subClass.documentType, storage)
            if (feature.referencedTypes.isNotEmpty()) hasDocumentReferences = true
            return storage
        } finally {
            // a mapping that could not be added takes its type back out, or its next attempt reads as a ring
            building.remove(mapping.documentType)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <R : Any> addSubClass(type: Class<*>, root: DocumentStorage<R>) {
        storages.put(type, SubClassDocumentStorage(type as Class<R>, root))
    }
}
