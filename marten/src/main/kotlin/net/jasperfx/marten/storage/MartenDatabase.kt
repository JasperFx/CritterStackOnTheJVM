package net.jasperfx.marten.storage

import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.internal.ClassLookup
import net.jasperfx.internal.KeyLookup
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.QuickAppendSignature
import net.jasperfx.marten.StartupCheckMessages
import net.jasperfx.marten.StartupChecks
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.marten.events.FlatTables
import net.jasperfx.marten.events.schema.EventStoreFeature
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.locks.AdvisoryLocks
import net.jasperfx.weasel.migrations.AttainLockResult
import net.jasperfx.weasel.migrations.DatabaseValidationException
import net.jasperfx.weasel.migrations.FeatureSchema
import net.jasperfx.weasel.migrations.GlobalLock
import net.jasperfx.weasel.migrations.PostgresqlDatabase
import net.jasperfx.weasel.migrations.ReconnectionOptions
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaPatchDifference
import java.sql.Connection
import java.time.Duration

/**
 * The database of one store: Marten's `MartenDatabase`, the schema half. It knows the store's features (Marten's
 * `StorageFeatures.AllActiveFeatures`), applies them under the store's advisory lock, and runs the store's
 * [StartupChecks] before it migrates anything.
 *
 * Everything here belongs to one store: the features, the migrator, the record of which features were checked. Two
 * stores in one JVM share nothing, not even when they are over one database.
 *
 * The data source is the application's: [close] leaves it open.
 */
internal class MartenDatabase(
    val options: StoreOptions,
    serializer: StoreSerializer,
    /** The tag types of the store's events (#51), registered and discovered, in the order of their tables. */
    val tagTypes: List<TagTypeRegistration>,
) : PostgresqlDatabase(
    options.migrationLogger,
    options.autoCreate,
    PostgresqlMigrator().also { it.nameDataLength = options.nameDataLength },
    options.storeName,
    options.dataSource,
    false,
) {
    val systemFunctions = SystemFunctionsFeature(Identifier.of(options.databaseSchemaName), migrator)
    val deadLetterEvents = DeadLetterEventFeature(Identifier.of(options.events.databaseSchemaName), migrator)

    /** The tables of the store's flat table projections (#50), with their functions. */
    val flatTables = FlatTables(options, serializer)
    val eventStore = EventStoreFeature(
        Identifier.of(options.events.databaseSchemaName), options.events, tagTypes, options.projections.schemaObjects(flatTables), migrator)

    /** The parameters of the store's own append function. */
    val appendSignature: QuickAppendSignature = QuickAppendSignature.expected(options.events, tagTypes)
    private val extended = ExtendedObjectsFeature(options.extendedSchemaObjects, migrator)
    private val hilo = HiloFeature(Identifier.of(options.databaseSchemaName), migrator)

    /** The store's background threads: the HiLo prefetches (#38) and the tombstone writes (#43). */
    val background = BackgroundWork(options)

    /** The HiLo sequences of the store's numeric ids (#38): Marten's `Sequences`. */
    val sequences = HiloSequences(this)

    // The document tables, by document type. Written once per type: at the store's start for a registered type, and
    // at its first use for any other (#34). Read on every schema operation and every first use, so a ClassLookup (#27).
    private val documents = ClassLookup<DocumentFeature>()
    private val documentTables = KeyLookup<DbObjectName, Class<*>>()

    /**
     * Give [mapping]'s table to the database: Marten's `StorageFeatures.MappingFor`. Refuses a second type on a table
     * another type has, which Marten reports as ambiguous aliases.
     */
    @Synchronized
    fun addDocument(mapping: DocumentMapping<*>, members: StoredMembers, references: DocumentReferences): DocumentFeature {
        val other = documentTables.get(mapping.tableName)
        if (other != null && other != mapping.documentType) throw InvalidDocumentException(
            "${mapping.documentType.name} and ${other.name} would both be stored in ${mapping.tableName.qualifiedName}: give one of them another alias")
        // built before anything is recorded: a mapping whose indexes name a member it does not have leaves nothing behind
        val feature = DocumentFeature(mapping, migrator, members, references)
        documentTables.put(mapping.tableName, mapping.documentType)
        documents.put(mapping.documentType, feature)
        return feature
    }

    /** The document types the foreign keys of [type]'s table point at; none for a type with no table of its own. */
    fun referencedTypes(type: Class<*>): List<Class<*>> = documents.get(type)?.referencedTypes ?: emptyList()

    /** The mapping of every document type this database has a table for, registered or mapped at first use. */
    fun documentMappings(): List<DocumentMapping<*>> = documents.values().map { it.mapping }

    /**
     * Marten's `AllActiveFeatures`: the system functions, the application's own objects (left out while nothing is
     * registered, marten StorageFeatures.HasRuntimeStorageFor), the documents by alias with each one after the
     * documents its foreign keys point at (Marten's `TopologicalSort` over `ReferencedTypes`), `mt_hilo` while a
     * document type has a numeric id (Marten's `SequenceIsRequired`), then the event store.
     */
    override fun buildFeatureSchemas(): List<FeatureSchema> {
        val features = ArrayList<FeatureSchema>()
        features.add(systemFunctions)
        if (options.extendedSchemaObjects.isNotEmpty()) features.add(extended)
        val byAlias = documents.values().sortedBy { it.mapping.alias }
        if (byAlias.none { it.referencedTypes.isNotEmpty() }) features.addAll(byAlias)
        else features.addAll(TopologicalOrder.sort(byAlias) { feature -> feature.referencedTypes.mapNotNull(documents::get) })
        features.add(deadLetterEvents)
        if (documents.values().any { it.mapping.hasNumericId }) features.add(hilo)
        features.add(eventStore)
        return features
    }

    private val applyLock = ApplyChangesLock(options.applyChangesLockId, options.applyChangesLockTimeout)

    /** True once the startup checks passed on this store. A failed check is made again on the next use. */
    @Volatile private var startupChecked = false

    /**
     * The feature for [featureType]: a feature's own class, or [EventEnvelope] for the event store, as Marten keys it
     * by `IEvent`, or a document type for its table. Looked up once per type: [ensureStorageExists] remembers the
     * answer.
     */
    override fun findFeature(featureType: Class<*>): FeatureSchema? {
        if (featureType == EventEnvelope::class.java) return eventStore
        return documents.get(featureType) ?: buildFeatureSchemas().firstOrNull { it.storageType == featureType }
    }

    /**
     * Apply every configured change under the store's advisory lock ([StoreOptions.applyChangesLockId], waited for up
     * to [StoreOptions.applyChangesLockTimeout]), after the startup checks. Throws when the lock cannot be had in time.
     */
    override fun applyAllConfiguredChangesToDatabase(override: AutoCreate?, reconnectionOptions: ReconnectionOptions?): SchemaPatchDifference {
        runStartupChecks()
        return applyAllConfiguredChangesToDatabase(applyLock, override, reconnectionOptions)
    }

    /**
     * Weasel's assert, after the startup checks. When it fails and the events schema holds the append function in
     * another form than this store's, the failure also says which settings of a .NET store give this store's form.
     */
    override fun assertDatabaseMatchesConfiguration() {
        val findings = runStartupChecks()
        try {
            super.assertDatabaseMatchesConfiguration()
        } catch (e: DatabaseValidationException) {
            throw StartupCheckMessages.otherForm(findings, options, appendSignature)?.let(e::withNote) ?: e
        }
    }

    /**
     * The observer is told when a migration replaced the append function it found in another form (#43): another
     * store with different event settings shares the schema, or this store's settings changed.
     */
    override fun migrationApplied(migration: SchemaMigration) {
        val found = StartupCheckMessages.replacedForms(migration, options, appendSignature) ?: return
        options.observer.eventAppendFunctionReplaced(found, appendSignature.arguments)
    }

    /**
     * Marten's `EnsureStorageExistsAsync`: check and migrate the storage of [featureType] the first time it is used,
     * and never under [AutoCreate.NONE]. The startup checks are made first, once per store, in every mode: they are
     * about what the store may do with the database, not about creating it.
     */
    fun ensureStorage(featureType: Class<*>) {
        if (!startupChecked) runStartupChecks()
        ensureStorageExists(featureType)
    }

    /**
     * Marten's `ResetSchemaExistenceChecks`, which resets its sequences too: a block held from a row that may have
     * been dropped is forgotten, so the next id comes from a new reservation.
     */
    override fun resetSchemaExistenceChecks() {
        super.resetSchemaExistenceChecks()
        sequences.reset()
    }

    /** Make the [StartupChecks] on a connection of their own, throw the one that fails, and answer what they read. */
    fun runStartupChecks(): StartupChecks.Findings {
        val findings = createConnection().use { StartupChecks.read(it, options) }
        StartupChecks.assertPassed(findings, options)
        startupChecked = true
        return findings
    }
}

/**
 * JasperFx's `TopologicalSort`: the items of a list, each after every item it depends on, in a depth-first walk of
 * the list in its order. An item the list does not hold and another depends on is placed too, as JasperFx places it.
 * An item met again while it is being placed (a ring) is left where the walk found it; the store refuses a ring of
 * document types before one can get here.
 */
internal object TopologicalOrder {
    fun <T> sort(source: Iterable<T>, dependencies: (T) -> Iterable<T>): List<T> {
        val sorted = ArrayList<T>()
        val visited = HashSet<T>()
        fun visit(item: T) {
            if (!visited.add(item)) return
            for (dependency in dependencies(item)) visit(dependency)
            sorted.add(item)
        }
        for (item in source) visit(item)
        return sorted
    }
}

/**
 * The lock a full apply holds: Marten's `ApplyChangesLockId`, tried until it is had or the wait is over as
 * `MartenActivator` does it, 50 ms apart at first and doubling to 250 ms. A lock attempt that finds the session gone
 * returns at once, for the caller to reconnect.
 */
internal class ApplyChangesLock(private val lockId: Int, private val timeout: Duration) : GlobalLock {
    override fun tryAttainLock(conn: Connection): AttainLockResult {
        val deadline = System.nanoTime() + timeout.toNanos()
        var delayMs = 50L
        while (true) {
            val result = AdvisoryLocks.tryGetGlobalLock(conn, lockId)
            if (result.succeeded || result.shouldReconnect) return result
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000
            if (remainingMs <= 0) return result
            Thread.sleep(minOf(delayMs, remainingMs))
            delayMs = minOf(delayMs * 2, 250L)
        }
    }

    override fun releaseLock(conn: Connection) = AdvisoryLocks.releaseGlobalLock(conn, lockId)
}
