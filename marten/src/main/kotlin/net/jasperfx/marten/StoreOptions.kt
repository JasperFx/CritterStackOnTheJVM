package net.jasperfx.marten

import net.jasperfx.events.DefaultTenantUsageDisabledException
import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.EventNamingStyle
import net.jasperfx.events.EventTypeNames
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.TenantIdStyle
import net.jasperfx.events.fetching.AggregateWriteCache
import net.jasperfx.events.fetching.RecentlyUsedAggregateWriteCache
import net.jasperfx.events.tags.EventTagRule
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.marten.events.ConfiguredTagTypes
import net.jasperfx.marten.events.DcbConflictScope
import net.jasperfx.weasel.Extension
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.RetryPolicy
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.WriteRetryRules
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.MigrationLogger
import net.jasperfx.weasel.schema.SchemaObject
import java.time.Clock
import java.time.Duration
import java.util.function.Consumer
import java.util.function.Function
import javax.sql.DataSource

/**
 * The configuration of one [DocumentStore]: Marten's `StoreOptions`. Immutable; built with [builder], from Java and
 * Kotlin alike, so the options a store hands out ([DocumentStore.options]) are read-only by construction (Marten's
 * `IReadOnlyStoreOptions`).
 *
 * Binary compatibility (#10): a new setting is a new [Builder] member and a new property here, never a new
 * constructor or method parameter.
 *
 * What is deliberately not a setting:
 * - **a connection string**: the store takes a [DataSource] and never closes it;
 * - **a page size**: a page is 255 statements and under 65,535 parameters (spike 1);
 * - **`restoreV8Defaults` / `restoreV9Defaults` and the flags behind them**: the store always has Marten 10's
 *   behaviour (bigint events, advanced async tracking, extended progression tracking, event skipping, side effects
 *   on inline projections, the event and fetch-for-writing metrics);
 * - **the JSON serializer**: one Jackson configuration with two settings ([serialization]); no mapper of the
 *   application's is used and there is no callback on the store's;
 * - **rich append**: an append is quick, with the application's timestamps or with the server's
 *   ([EventStoreOptions.appendMode]).
 */
class StoreOptions private constructor(b: Builder) {
    /** Where every connection comes from. The store never closes it. */
    val dataSource: DataSource = b.dataSource

    /**
     * The store's name: Marten's `StoreName`, `Marten` by default. Carried to the [observer] ([StoreObserver.forStore])
     * and so on every metric, and the source of the default [applyChangesLockId]. Give every store of an application
     * its own name.
     */
    val storeName: String = b.storeName

    /** The schema of documents and of Marten's system functions, lower-cased: Marten's `DatabaseSchemaName`. */
    val databaseSchemaName: String = b.databaseSchemaName

    /** What the store may change in the database on its own: Marten's `AutoCreateSchemaObjects`. */
    val autoCreate: AutoCreate = b.autoCreate

    /**
     * The limit on one command, 5 seconds as in Marten. Applied to the store's own calls here; how a session enforces
     * it (the driver's query timeout or a server `statement_timeout`) is settled with sessions.
     */
    val commandTimeout: Duration = b.commandTimeout

    /** PostgreSQL's `NAMEDATALEN`, 64 unless the server was built with another: Marten's `NameDataLength`. */
    val nameDataLength: Int = b.nameDataLength

    /**
     * The advisory lock a full apply of the schema holds: Marten's `ApplyChangesLockId`. 4004 (Marten's) for the
     * default [storeName], so a JVM store and a .NET store migrating one schema wait for each other; a named store
     * gets an id derived from its name ([AdvisoryLockIds.forStoreName]), the same in every process, so two stores
     * sharing a database do not wait on each other's migrations while every replica of one store does.
     */
    val applyChangesLockId: Int = b.applyChangesLockId ?: AdvisoryLockIds.forStoreName(b.storeName)

    /** How long a full apply waits for [applyChangesLockId] before it fails: Marten's `ApplyChangesLockTimeout`. */
    val applyChangesLockTimeout: Duration = b.applyChangesLockTimeout

    /** How a tenant id is corrected wherever one enters the store: Marten's `TenantIdStyle`. */
    val tenantIdStyle: TenantIdStyle = b.tenantIdStyle

    /** Whether the default tenant may be used: Marten's `Advanced.DefaultTenantUsageEnabled`. */
    val defaultTenantUsageEnabled: Boolean = b.defaultTenantUsageEnabled

    /** The event store's settings: Marten's `Events`. */
    val events: EventStoreOptions = b.events.build(b.databaseSchemaName)

    /** The store's projections (#8): Marten's `Projections`. */
    val projections: ProjectionOptions = b.projections.build()

    /** Retries and re-runs. */
    val resilience: ResilienceOptions = b.resilience.build()

    /**
     * The JSON settings: enum storage, casing, and modules for types the application does not own. Marten's
     * `UseSystemTextJsonForSerialization`. The store builds its serializer from them ([DocumentStore.serializer]).
     */
    val serialization: SerializationOptions = b.serialization.build()

    /**
     * Tables, functions and sequences of the application's own, migrated with the store: Marten's
     * `Storage.ExtendedSchemaObjects`.
     */
    val extendedSchemaObjects: List<SchemaObject> =
        if (b.useNGramSearchWithUnaccent && b.extended.none { it is Extension && it.extensionName == UNACCENT }) java.util.List.copyOf(b.extended + Extension(UNACCENT))
        else java.util.List.copyOf(b.extended)

    /**
     * Whether an ngram index, and the ngram search that reads it, take the accents off the text first (#42): Marten's
     * `Advanced.UseNGramSearchWithUnaccent`. It is the second argument of `mt_grams_vector` in every ngram index of
     * the store, so it is part of each index's definition, and a .NET store sharing the schema must be set the same
     * way. When it is on, the PostgreSQL extension `unaccent` is one of the store's schema objects, as in Marten:
     * creating it needs a role that may create an extension.
     */
    val useNGramSearchWithUnaccent: Boolean = b.useNGramSearchWithUnaccent

    // The extension this store added for the setting above, so that toBuilder() does not carry it to a store without it
    private val addedUnaccent: Boolean = extendedSchemaObjects.size > b.extended.size

    /**
     * The conventions applied to every document type's mapping, in the order they were added: Marten's
     * `Policies.ForAllDocuments` and `Policies.OnDocuments`. They are applied last added first, as Marten applies
     * them, so of two that set the same value the one added first wins. A type's annotations and its own settings
     * win over them.
     */
    val documentPolicies: List<DocumentPolicy> = java.util.List.copyOf(b.policies)

    /**
     * The HiLo settings of every `int` and `long` id whose document type has none of its own: Marten's
     * `Advanced.HiloSequenceDefaults`. Marten's defaults unless changed.
     */
    val hiloSequenceDefaults: HiloSettings = b.hiloSequenceDefaults

    /**
     * How an enum is held in a duplicated field's column (#42): Marten's `Advanced.DuplicatedFieldEnumStorage`. The
     * serializer's enum storage unless it was set: an integer column for [EnumStorage.AS_INTEGER], a `varchar` one
     * holding the constant's name for [EnumStorage.AS_STRING].
     */
    val duplicatedFieldEnumStorage: EnumStorage = b.duplicatedFieldEnumStorage ?: serialization.enumStorage

    /**
     * Whether a duplicated `Instant` or `LocalDateTime` (.NET's `DateTime`) is a `timestamp without time zone`
     * column (the default, true) or a `timestamp with time zone` one: Marten's
     * `Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime` (#42).
     */
    val duplicatedFieldUseTimestampWithoutTimeZoneForDateTime: Boolean = b.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime

    /**
     * The document types the application registered, each with its mapping, in registration order: Marten's
     * `Schema.For<T>()` and `RegisterDocumentType<T>()`. A type that is not here is mapped the first time a session
     * uses it ([DocumentStore.mappingFor]), by the policies and its annotations alone.
     */
    val documentMappings: List<DocumentMapping<*>> = buildDocumentMappings(b)

    /**
     * The registered types, then the documents the store's projections publish and nobody registered: a snapshot's
     * table is part of the store's schema as soon as the projection is, as in Marten. The document of a projection
     * that aggregates is mapped by Marten's `ProjectionDocumentPolicy` (numeric revisions, which for a single-stream
     * projection follow the stream's version); what an event projection stores is an ordinary document. A type that
     * is only aggregated live has no table.
     */
    private fun buildDocumentMappings(b: Builder): List<DocumentMapping<*>> {
        val mappings = ArrayList<DocumentMapping<*>>()
        for (explicit in b.documents.values) {
            mappings.add(DocumentMapping.build(explicit, documentPolicies, databaseSchemaName, projections.aggregateFor(explicit.documentType)))
        }
        for (type in projections.allPublishedTypes()) {
            val mapped = mappings.any { it.documentType == type || it.subClasses.any { subClass -> subClass.documentType == type } }
            if (!mapped) mappings.add(mappingForUnregistered(type))
        }
        return java.util.List.copyOf(mappings)
    }

    init {
        // a class is stored in one place: its own table, or the table of one hierarchy
        val owners = HashMap<Class<*>, Class<*>>()
        for (mapping in documentMappings) owners[mapping.documentType] = mapping.documentType
        for (mapping in documentMappings) {
            for (subClass in mapping.subClasses) {
                val other = owners.put(subClass.documentType, mapping.documentType) ?: continue
                throw InvalidDocumentException(
                    if (other == subClass.documentType) "${subClass.documentType.name} is registered as a document type of its own and as a sub-class of " +
                        "${mapping.documentType.name}. It can be stored in one table only"
                    else "${subClass.documentType.name} is a sub-class in the hierarchies of ${other.name} and ${mapping.documentType.name}. " +
                        "It can be stored in one table only")
            }
        }
    }

    /** The mapping of a type the application did not register: the policies and the type's annotations. */
    internal fun <T : Any> mappingForUnregistered(type: Class<T>): DocumentMapping<T> =
        DocumentMapping.build(DocumentMapping.Builder(type), documentPolicies, databaseSchemaName, projections.aggregateFor(type))

    /** Told about every command, bound to [storeName] ([StoreObserver.forStore]). */
    val observer: StoreObserver = b.observer.forStore(b.storeName)

    /** Told about every DDL statement a migration runs. */
    val migrationLogger: MigrationLogger = b.migrationLogger

    /**
     * The listeners of every session this store opens, in calling order: Marten's `StoreOptions.Listeners`. The
     * store-agnostic commit listeners ([Builder.commitListener]) are among them, wrapped.
     */
    val listeners: List<DocumentSessionListener> = java.util.List.copyOf(b.listeners)

    /** Asked for a new session's correlation and causation ids. [CorrelationSource.NONE] by default. */
    val correlationSource: CorrelationSource = b.correlationSource

    /**
     * [tenantId] as the store keeps it: Marten's `MaybeCorrectTenantId`. Null, empty and the default tenant all
     * become the default tenant; anything else follows [tenantIdStyle].
     */
    fun maybeCorrectTenantId(tenantId: String?): String = tenantIdStyle.correct(tenantId)

    /**
     * [maybeCorrectTenantId], refusing the default tenant when [defaultTenantUsageEnabled] is off. Every call that
     * takes a tenant id goes through this.
     */
    fun resolveTenantId(tenantId: String?): String {
        val corrected = tenantIdStyle.correct(tenantId)
        if (!defaultTenantUsageEnabled && TenantIdStyle.isDefaultTenant(corrected)) throw DefaultTenantUsageDisabledException()
        return corrected
    }

    /** A builder holding these settings, for a second store that differs in a few of them. */
    fun toBuilder(): Builder {
        val builder = Builder(dataSource)
            .storeName(storeName).databaseSchemaName(databaseSchemaName).autoCreate(autoCreate).commandTimeout(commandTimeout)
            .nameDataLength(nameDataLength).applyChangesLockTimeout(applyChangesLockTimeout).tenantIdStyle(tenantIdStyle)
            .defaultTenantUsageEnabled(defaultTenantUsageEnabled).observer(unboundObserver).migrationLogger(migrationLogger)
        builder.applyChangesLockId = explicitLockId
        builder.events = events.toBuilder(databaseSchemaName)
        builder.projections = projections.toBuilder()
        builder.resilience = resilience.toBuilder()
        builder.serialization = serialization.toBuilder()
        builder.extended.addAll(if (addedUnaccent) extendedSchemaObjects.dropLast(1) else extendedSchemaObjects)
        builder.useNGramSearchWithUnaccent = useNGramSearchWithUnaccent
        for (mapping in documentMappings) builder.documents[mapping.documentType] = mapping.toBuilder()
        builder.policies.addAll(documentPolicies)
        builder.hiloSequenceDefaults = hiloSequenceDefaults
        builder.duplicatedFieldEnumStorage = explicitDuplicatedFieldEnumStorage
        builder.duplicatedFieldUseTimestampWithoutTimeZoneForDateTime = duplicatedFieldUseTimestampWithoutTimeZoneForDateTime
        builder.listeners.addAll(listeners)
        builder.correlationSource = correlationSource
        return builder
    }

    // Kept apart from duplicatedFieldEnumStorage so that toBuilder() with another serializer setting still follows it
    private val explicitDuplicatedFieldEnumStorage: EnumStorage? = b.duplicatedFieldEnumStorage

    // Kept apart from applyChangesLockId so that toBuilder().storeName(other) still derives the other store's id
    private val explicitLockId: Int? = b.applyChangesLockId

    // The observer as it was given, so that a copy under another name binds it again
    private val unboundObserver: StoreObserver = b.observer

    init {
        // Marten's Projections.AssertValidity, the last step: a projection that validates itself is handed the whole options
        projections.assertValidity(this)
    }

    override fun toString(): String =
        "StoreOptions(storeName=$storeName, databaseSchemaName=$databaseSchemaName, autoCreate=$autoCreate, events=$events, serialization=$serialization)"

    /** Every setting starts at Marten 10's default; [build] may be called more than once. */
    class Builder internal constructor(internal val dataSource: DataSource) {
        internal var storeName: String = DEFAULT_STORE_NAME
        internal var databaseSchemaName: String = DEFAULT_SCHEMA
        internal var autoCreate: AutoCreate = AutoCreate.CREATE_OR_UPDATE
        internal var commandTimeout: Duration = Duration.ofSeconds(5)
        internal var nameDataLength: Int = 64
        internal var applyChangesLockId: Int? = null
        internal var applyChangesLockTimeout: Duration = Duration.ofSeconds(10)
        internal var tenantIdStyle: TenantIdStyle = TenantIdStyle.CASE_SENSITIVE
        internal var defaultTenantUsageEnabled: Boolean = true
        internal var events: EventStoreOptions.Builder = EventStoreOptions.Builder()
        internal var projections: ProjectionOptions.Builder = ProjectionOptions.Builder()
        internal var resilience: ResilienceOptions.Builder = ResilienceOptions.Builder()
        internal var serialization: SerializationOptions.Builder = SerializationOptions.Builder()
        internal val extended: MutableList<SchemaObject> = ArrayList()
        internal val documents: MutableMap<Class<*>, DocumentMapping.Builder<*>> = LinkedHashMap()
        internal val policies: MutableList<DocumentPolicy> = ArrayList()
        internal var hiloSequenceDefaults: HiloSettings = HiloSettings.Builder().build()
        internal var duplicatedFieldEnumStorage: EnumStorage? = null
        internal var duplicatedFieldUseTimestampWithoutTimeZoneForDateTime: Boolean = true
        internal var useNGramSearchWithUnaccent: Boolean = false
        internal var observer: StoreObserver = StoreObserver.NONE
        internal var migrationLogger: MigrationLogger = MigrationLogger.DEFAULT
        internal val listeners: MutableList<DocumentSessionListener> = ArrayList()
        internal var correlationSource: CorrelationSource = CorrelationSource.NONE

        fun storeName(value: String): Builder {
            require(value.isNotBlank()) { "storeName must not be blank" }
            storeName = value
            return this
        }

        /** The schema of documents and system functions. Lower-cased, as Marten does; any legal schema name. */
        fun databaseSchemaName(value: String): Builder {
            databaseSchemaName = schemaName(value)
            return this
        }

        fun autoCreate(value: AutoCreate): Builder { autoCreate = value; return this }

        fun commandTimeout(value: Duration): Builder {
            require(!value.isNegative && !value.isZero) { "commandTimeout must be positive" }
            commandTimeout = value
            return this
        }

        fun nameDataLength(value: Int): Builder {
            require(value in 2..Identifier.MAX_BYTES + 1) { "nameDataLength must be between 2 and ${Identifier.MAX_BYTES + 1}" }
            nameDataLength = value
            return this
        }

        /** An explicit lock id, for a store that must share (or avoid) another store's. */
        fun applyChangesLockId(value: Int): Builder { applyChangesLockId = value; return this }

        fun applyChangesLockTimeout(value: Duration): Builder {
            require(!value.isNegative) { "applyChangesLockTimeout must not be negative" }
            applyChangesLockTimeout = value
            return this
        }

        fun tenantIdStyle(value: TenantIdStyle): Builder { tenantIdStyle = value; return this }

        fun defaultTenantUsageEnabled(value: Boolean): Builder { defaultTenantUsageEnabled = value; return this }

        /** Change the event store's settings: `events(e -> e.streamIdentity(StreamIdentity.AS_STRING))`. */
        fun events(configure: Consumer<EventStoreOptions.Builder>): Builder { configure.accept(events); return this }

        /** Register projections: `projections(p -> p.add(new TripProjection(), ProjectionLifecycle.LIVE))`. */
        fun projections(configure: Consumer<ProjectionOptions.Builder>): Builder { configure.accept(projections); return this }

        /** Change the retry settings: `resilience(r -> r.writeRetryRules(WriteRetryRuleSet.MARTEN_PARITY))`. */
        fun resilience(configure: Consumer<ResilienceOptions.Builder>): Builder { configure.accept(resilience); return this }

        /**
         * Change the JSON settings: `serialization(s -> s.enumStorage(EnumStorage.AS_STRING).casing(Casing.CAMEL_CASE))`.
         * Enum storage, casing and modules are all there is: JSON is not pluggable.
         */
        fun serialization(configure: Consumer<SerializationOptions.Builder>): Builder { configure.accept(serialization); return this }

        /**
         * A table, function or sequence of the application's own, created and migrated with the store's objects:
         * Marten's `Storage.ExtendedSchemaObjects.Add`.
         */
        fun addSchemaObject(value: SchemaObject): Builder { extended += value; return this }

        /**
         * Register [type] as a document with the default mapping, so that its table is created with the store's
         * other objects and not at its first use: Marten's `RegisterDocumentType<T>()`.
         */
        fun registerDocumentType(type: Class<*>): Builder {
            documents.getOrPut(type) { DocumentMapping.Builder(type.asSubclass(Any::class.java)) }
            return this
        }

        /**
         * Register [type] and change its mapping: `document(Invoice.class, m -> m.useNumericRevisions(true))`.
         * Marten's `Schema.For<T>()`. Calling it again for the same type goes on from the earlier call.
         */
        fun <T : Any> document(type: Class<T>, configure: Consumer<DocumentMapping.Builder<T>>): Builder {
            @Suppress("UNCHECKED_CAST")
            val mapping = documents.getOrPut(type) { DocumentMapping.Builder(type) } as DocumentMapping.Builder<T>
            configure.accept(mapping)
            return this
        }

        /**
         * Add a convention for every document type's mapping: Marten's `Policies.OnDocuments(policy)`. The policy
         * added last runs first, as in Marten, so of two policies that set the same value the one added first wins;
         * a type's annotations and its own [document] settings win over every policy.
         */
        fun documentPolicy(value: DocumentPolicy): Builder { policies += value; return this }

        /**
         * A convention for every document type's mapping, as a lambda: Marten's `Policies.ForAllDocuments`.
         * `forAllDocuments(m -> m.useNumericRevisions(true))`; the lambda reads the type from `m.getDocumentType()`.
         */
        fun forAllDocuments(configure: Consumer<DocumentMapping.Builder<*>>): Builder =
            documentPolicy(DocumentPolicy { mapping -> configure.accept(mapping) })

        /**
         * Every document type is stored with conjoined tenancy, except the types annotated [SingleTenanted] and the
         * ones the application maps with `singleTenanted()`: Marten's `Policies.AllDocumentsAreMultiTenanted()`.
         */
        fun allDocumentsAreMultiTenanted(): Builder = documentPolicy(DocumentPolicy { mapping -> mapping.multiTenanted() })

        /**
         * Every document type is stored with optimistic concurrency on its Guid version, except the ones stored with
         * numeric revisions: Marten's `Policies.AllDocumentsEnforceOptimisticConcurrency()`.
         */
        fun allDocumentsEnforceOptimisticConcurrency(): Builder =
            documentPolicy(DocumentPolicy { mapping -> mapping.useOptimisticConcurrency(true) })

        /**
         * Every document type is soft-deleted: Marten's `Policies.AllDocumentsSoftDeleted()`. A type is taken out
         * again with `deleteStyle(DeleteStyle.REMOVE)` in its own mapping.
         */
        fun allDocumentsSoftDeleted(): Builder = documentPolicy(DocumentPolicy { mapping -> mapping.softDeleted() })

        /**
         * No document table has `mt_last_modified`, `mt_dotnet_type` or the Guid `mt_version`, for leaner storage:
         * Marten's `Policies.DisableInformationalFields()`. A type guarded by its version keeps `mt_version`.
         */
        fun disableInformationalFields(): Builder =
            documentPolicy(DocumentPolicy { mapping -> mapping.metadata { it.disableInformationalFields() } })

        /**
         * The HiLo settings of every `int` and `long` id whose document type has none of its own: Marten's
         * `Advanced.HiloSequenceDefaults`. `hiloSequenceDefaults(h -> h.maxLo(100))`; calling it again goes on from
         * the earlier call. A type's own settings ([DocumentMapping.Builder.hiloSettings], [HiloSequence]) replace
         * these as a whole.
         */
        fun hiloSequenceDefaults(configure: Consumer<HiloSettings.Builder>): Builder {
            val settings = hiloSequenceDefaults.toBuilder()
            configure.accept(settings)
            hiloSequenceDefaults = settings.build()
            return this
        }

        /**
         * Hold a duplicated enum as its integer or as its name, whatever the serializer writes into the document:
         * Marten's `Advanced.DuplicatedFieldEnumStorage`. Not set, it follows the serializer.
         */
        fun duplicatedFieldEnumStorage(value: EnumStorage): Builder { duplicatedFieldEnumStorage = value; return this }

        /**
         * False makes the column of a duplicated `Instant` or `LocalDateTime` a `timestamp with time zone`: Marten's
         * `Advanced.DuplicatedFieldUseTimestampWithoutTimeZoneForDateTime`. True by default.
         */
        fun duplicatedFieldUseTimestampWithoutTimeZoneForDateTime(value: Boolean): Builder {
            duplicatedFieldUseTimestampWithoutTimeZoneForDateTime = value
            return this
        }

        /**
         * Take the accents off the text in every ngram index and ngram search of the store: Marten's
         * `Advanced.UseNGramSearchWithUnaccent`. Off by default. On, the store's schema has the `unaccent` extension.
         */
        fun useNGramSearchWithUnaccent(value: Boolean): Builder { useNGramSearchWithUnaccent = value; return this }

        fun observer(value: StoreObserver): Builder { observer = value; return this }

        fun migrationLogger(value: MigrationLogger): Builder { migrationLogger = value; return this }

        /** Add a listener called around `saveChanges()` of every session of the store. */
        fun listener(value: DocumentSessionListener): Builder { listeners += value; return this }

        /**
         * Add a store-agnostic listener (JasperFx's `IDocumentCommitListener`, or `IDocumentSaveListener` for one
         * that is also told before the save): Marten's `AddCommitListener`. It runs in order with [listener]'s.
         */
        fun commitListener(value: net.jasperfx.documents.DocumentCommitListener): Builder {
            listeners += net.jasperfx.marten.sessions.SaveListenerAdapter(value)
            return this
        }

        /** Where a new session's correlation and causation ids come from. */
        fun correlationSource(value: CorrelationSource): Builder { correlationSource = value; return this }

        fun build(): StoreOptions = StoreOptions(this)

        /** [build], then [DocumentStore.forOptions]. */
        fun buildStore(): DocumentStore = DocumentStore.forOptions(build())
    }

    companion object {
        /** The PostgreSQL extension Marten adds to the schema under `UseNGramSearchWithUnaccent`. */
        private const val UNACCENT: String = "unaccent"

        /** Marten's `StoreOptions.DefaultDatabaseSchemaName`. */
        const val DEFAULT_SCHEMA: String = "public"

        /** Marten's default `StoreName`. */
        const val DEFAULT_STORE_NAME: String = "Marten"

        /** Options over [dataSource], every other setting at its default. */
        @JvmStatic fun builder(dataSource: DataSource): Builder = Builder(dataSource)

        /** Marten lower-cases a schema name; [Identifier] refuses what PostgreSQL would not take. */
        internal fun schemaName(value: String): String {
            val lowered = value.trim().lowercase()
            Identifier.of(lowered)
            return lowered
        }
    }
}

/**
 * The event store's settings: Marten's `Events` (`EventGraph`). Immutable; changed through
 * [StoreOptions.Builder.events].
 */
class EventStoreOptions private constructor(b: Builder, storeSchema: String) {
    /** The schema of the event store's tables and functions; the store's own unless set: Marten's `Events.DatabaseSchemaName`. */
    val databaseSchemaName: String = b.databaseSchemaName ?: storeSchema

    /** Guid or string stream ids: Marten's `Events.StreamIdentity`. */
    val streamIdentity: StreamIdentity = b.streamIdentity

    /** Single, or conjoined (a `tenant_id` in every stream's key): Marten's `Events.TenancyStyle`. */
    val tenancyStyle: TenancyStyle = b.tenancyStyle

    /** The opt-in event metadata, all off as in Marten 10: Marten's `Events.MetadataConfig`. */
    val metadata: EventMetadataOptions = EventMetadataOptions(b.correlationId, b.causationId, b.headers, b.userName)

    /** A unique index on `mt_events.id`: Marten's `Events.EnableUniqueIndexOnEventId`. */
    val enableUniqueIndexOnEventId: Boolean = b.enableUniqueIndexOnEventId

    /** An index on `mt_events (type, seq_id)`: Marten's `Events.EnableEventTypeIndex`. */
    val enableEventTypeIndex: Boolean = b.enableEventTypeIndex

    /**
     * Keep the aggregate a session fetched for writing in that session, so fetching it again for the same id takes
     * no round trip: Marten's `Events.UseIdentityMapForAggregates`. On by default, as in Marten 10. It applies to
     * lightweight sessions too.
     */
    val useIdentityMapForAggregates: Boolean = b.useIdentityMapForAggregates

    /** The aggregate types `fetchForWriting` keeps between sessions: Marten's `Events.CacheAggregatesForWriting<T>()`. None unless set. */
    val cachedAggregateTypes: Set<Class<*>> = java.util.Collections.unmodifiableSet(LinkedHashSet(b.cachedAggregateTypes))

    /** How many aggregates the store's own write cache keeps at most, of every type together. */
    val aggregateWriteCacheSizeLimit: Int = b.aggregateWriteCacheSizeLimit

    /** The application's own cache for [cachedAggregateTypes], or null for the store's: Marten's `Events.AggregateWriteCaching.Cache`. */
    val aggregateWriteCache: AggregateWriteCache? = b.aggregateWriteCache

    /**
     * Ask every new stream for its stream type: Marten's `Events.UseMandatoryStreamTypeDeclaration`. Off by default,
     * as in Marten. With it on, a `startStream` that names no aggregate type is refused at the call
     * (`StreamTypeMissingException`), and a plain `append` that would start its stream without one is refused by the
     * save (`MandatoryStreamTypeAppendException`), with nothing written.
     */
    val useMandatoryStreamTypeDeclaration: Boolean = b.useMandatoryStreamTypeDeclaration

    /**
     * How an append is written: Marten's `Events.AppendMode`. `QUICK_WITH_SERVER_TIMESTAMPS`, Marten 10's default,
     * unless set: every event is stamped by the store's [clock], or carries the timestamp the application gave it.
     * Under `QUICK` an append is stamped by the database server (`now()`, the transaction's start), and only a
     * `startStream` keeps the application's timestamps, as in Marten. There is no rich append on the JVM. The mode
     * decides the parameters of `mt_quick_append_events`, so a .NET store sharing the database has the same one.
     */
    val appendMode: EventAppendMode = b.appendMode

    /**
     * Lock a stream's row `for update` while a save appends to it, where the default is `for no key update`:
     * Marten's `Events.UseExclusiveLockOnConcurrentAppends`. Off by default, as in Marten. The lock is taken by
     * `mt_quick_append_events`, and by the statement that locks the rows of a save with several streams; it lasts
     * until the save's transaction ends. With it on, a transaction that inserts into a table with a foreign key to
     * `mt_streams` waits for the append too.
     */
    val useExclusiveLockOnConcurrentAppends: Boolean = b.useExclusiveLockOnConcurrentAppends

    /**
     * The event types registered up front: Marten's `Events.AddEventType`. A type is also registered the first time
     * it is appended. Registering matters for reading: an event another runtime wrote is found by its alias, and
     * only a registered type has one. A sealed type registers what it permits.
     */
    val eventTypes: List<Class<*>> = java.util.List.copyOf(b.eventTypes)

    /**
     * The types of the application's own that name a stream: each wraps exactly one `UUID` (in a store whose streams
     * are named by a Guid) or one `String` (by a string), by the document id rule: a record with one component, or
     * a class with one field, a Kotlin value class among them. `startStream`, `append` and the appends that name a
     * version or a lock take a value of a declared type as the stream id and write the value it wraps. Nothing is
     * scanned and no other type is taken: a call that leaves the stream id out would otherwise compile, with its
     * first event read as the id.
     */
    val streamIdTypes: List<Class<*>> = java.util.List.copyOf(b.streamIdTypes)

    /** The aliases given to event types apart from their class names: Marten's `Events.MapEventType`. */
    val eventTypeAliases: Map<Class<*>, String> = java.util.Collections.unmodifiableMap(LinkedHashMap(b.eventTypeAliases))

    /**
     * How an event type's alias (the `type` column) is derived from its class when the type is given none:
     * Marten's `Events.EventNamingStyle`. The classic name unless set: the class's simple name, snake-cased.
     */
    val namingStyle: EventNamingStyle = b.namingStyle

    /**
     * The naming style in force when each of [eventTypes] was registered. Marten names an event type where it is
     * added (`AddEventType` builds the mapping), so a type added before the style is set keeps the earlier style's
     * name; the store registers each type under the style of its own call.
     */
    internal val eventTypeNamingStyles: Map<Class<*>, EventNamingStyle> = java.util.Collections.unmodifiableMap(LinkedHashMap(b.eventTypeNamingStyles))

    /**
     * Indexes on the event store's tables that a migration leaves alone: Marten's `Events.IgnoredIndexes`. An index
     * of one of these names that is in the database and not in the store's model is neither reported nor dropped.
     */
    val ignoredIndexes: List<String> = java.util.List.copyOf(b.ignoredIndexes)

    /**
     * The event tag types, in the order they were registered: Marten's `Events.TagTypes` as configured. Each has a
     * table of its own and a parameter of `mt_quick_append_events`, in this order, so a .NET store on the same schema
     * registers the same types in the same order. The store adds the ones it finds by itself ([autoDiscoverTagTypes]).
     */
    val tagTypes: List<TagTypeRegistration> = java.util.List.copyOf(b.tagTypes.tagTypes().map(TagTypeRegistration::copy))

    /** The rules that derive tags from an event's data, in order: Marten's `Events.TagRules`. */
    val tagRules: List<EventTagRule> = b.tagTypes.tagRules()

    /**
     * Whether the store registers the tag types it can find by itself: Marten's `Events.AutoDiscoverTagTypes`, on by
     * default as in Marten 10. They are the strong-typed id of each registered aggregate projection, for its aggregate,
     * and the type of each [net.jasperfx.events.DcbTag] member of the event types known when the store is built.
     */
    val autoDiscoverTagTypes: Boolean = b.autoDiscoverTagTypes

    /** What makes a later append conflict with a boundary read by its tags: Marten's `Events.DcbConflictScope`. */
    val dcbConflictScope: DcbConflictScope = b.dcbConflictScope

    /**
     * The clock that stamps an event's timestamp when the application set none: Marten's `Events.TimeProvider`.
     * Read once per stream in a save, and cut to microseconds as Npgsql cuts it.
     */
    val clock: Clock = b.clock

    private val explicitSchema: String? = b.databaseSchemaName

    internal fun toBuilder(storeSchema: String): Builder {
        val builder = Builder().streamIdentity(streamIdentity).tenancyStyle(tenancyStyle).clock(clock)
        builder.eventTypes.addAll(eventTypes)
        builder.eventTypeNamingStyles.putAll(eventTypeNamingStyles)
        builder.eventTypeAliases.putAll(eventTypeAliases)
        builder.streamIdTypes.addAll(streamIdTypes)
        builder.ignoredIndexes.addAll(ignoredIndexes)
        builder.cachedAggregateTypes.addAll(cachedAggregateTypes)
        builder.aggregateWriteCacheSizeLimit = aggregateWriteCacheSizeLimit
        builder.namingStyle(namingStyle)
        builder
            .correlationIdEnabled(metadata.correlationIdEnabled).causationIdEnabled(metadata.causationIdEnabled)
            .headersEnabled(metadata.headersEnabled).userNameEnabled(metadata.userNameEnabled)
            .enableUniqueIndexOnEventId(enableUniqueIndexOnEventId).enableEventTypeIndex(enableEventTypeIndex)
            .useIdentityMapForAggregates(useIdentityMapForAggregates).aggregateWriteCache(aggregateWriteCache)
            .useMandatoryStreamTypeDeclaration(useMandatoryStreamTypeDeclaration)
            .appendMode(appendMode).useExclusiveLockOnConcurrentAppends(useExclusiveLockOnConcurrentAppends)
            .autoDiscoverTagTypes(autoDiscoverTagTypes).dcbConflictScope(dcbConflictScope)
        for (tag in tagTypes) builder.tagTypes.keep(tag.copy())
        for (rule in tagRules) builder.tagTypes.keep(rule)
        builder.databaseSchemaName = explicitSchema
        return builder
    }

    override fun toString(): String =
        "EventStoreOptions(databaseSchemaName=$databaseSchemaName, streamIdentity=$streamIdentity, tenancyStyle=$tenancyStyle, metadata=$metadata, " +
            "appendMode=$appendMode, useExclusiveLockOnConcurrentAppends=$useExclusiveLockOnConcurrentAppends)"

    class Builder internal constructor() {
        internal var databaseSchemaName: String? = null
        internal var streamIdentity: StreamIdentity = StreamIdentity.AS_GUID
        internal var tenancyStyle: TenancyStyle = TenancyStyle.SINGLE
        internal var correlationId: Boolean = false
        internal var causationId: Boolean = false
        internal var headers: Boolean = false
        internal var userName: Boolean = false
        internal var enableUniqueIndexOnEventId: Boolean = false
        internal var enableEventTypeIndex: Boolean = false
        internal var useIdentityMapForAggregates: Boolean = true
        internal val cachedAggregateTypes: LinkedHashSet<Class<*>> = LinkedHashSet()
        internal var aggregateWriteCacheSizeLimit: Int = RecentlyUsedAggregateWriteCache.DEFAULT_SIZE_LIMIT
        internal var aggregateWriteCache: AggregateWriteCache? = null
        internal var useMandatoryStreamTypeDeclaration: Boolean = false
        internal var appendMode: EventAppendMode = EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS
        internal var useExclusiveLockOnConcurrentAppends: Boolean = false
        internal val eventTypes: LinkedHashSet<Class<*>> = LinkedHashSet()
        internal val eventTypeNamingStyles: LinkedHashMap<Class<*>, EventNamingStyle> = LinkedHashMap()
        internal val eventTypeAliases: LinkedHashMap<Class<*>, String> = LinkedHashMap()
        internal val streamIdTypes: LinkedHashSet<Class<*>> = LinkedHashSet()
        internal val ignoredIndexes: LinkedHashSet<String> = LinkedHashSet()
        internal var namingStyle: EventNamingStyle = EventNamingStyle.CLASSIC_TYPE_NAME
        internal var clock: Clock = Clock.systemUTC()
        internal val tagTypes: ConfiguredTagTypes = ConfiguredTagTypes()
        internal var autoDiscoverTagTypes: Boolean = true
        internal var dcbConflictScope: DcbConflictScope = DcbConflictScope.TAG_VALUE_AND_EVENT_TYPE

        /** A schema for the event store apart from the documents'. Lower-cased, as Marten does. */
        fun databaseSchemaName(value: String): Builder { databaseSchemaName = StoreOptions.schemaName(value); return this }
        fun streamIdentity(value: StreamIdentity): Builder { streamIdentity = value; return this }
        fun tenancyStyle(value: TenancyStyle): Builder { tenancyStyle = value; return this }
        /** Marten's `MetadataConfig.CorrelationIdEnabled`. */
        fun correlationIdEnabled(value: Boolean): Builder { correlationId = value; return this }
        /** Marten's `MetadataConfig.CausationIdEnabled`. */
        fun causationIdEnabled(value: Boolean): Builder { causationId = value; return this }
        /** Marten's `MetadataConfig.HeadersEnabled`. */
        fun headersEnabled(value: Boolean): Builder { headers = value; return this }
        /** Marten's `MetadataConfig.UserNameEnabled`. */
        fun userNameEnabled(value: Boolean): Builder { userName = value; return this }
        /** Marten's `MetadataConfig.EnableAll()`. */
        fun enableAllMetadata(): Builder { correlationId = true; causationId = true; headers = true; userName = true; return this }
        fun enableUniqueIndexOnEventId(value: Boolean): Builder { enableUniqueIndexOnEventId = value; return this }
        fun enableEventTypeIndex(value: Boolean): Builder { enableEventTypeIndex = value; return this }
        fun useIdentityMapForAggregates(value: Boolean): Builder { useIdentityMapForAggregates = value; return this }

        /**
         * Keep aggregates of [aggregateType] in this process between sessions, so that a `fetchForWriting` goes on from
         * the last one instead of loading it or reading its whole stream: Marten's `CacheAggregatesForWriting<T>()`. Off
         * for every type that is not named here. The stream's version and its newer events are read from the database at
         * every fetch, and the save still checks the version, so an entry that is behind costs a longer read and never
         * a wrong aggregate.
         *
         * **The aggregate a fetch returned belongs to the cache once its session has saved.** Neither change it outside
         * its `evolve` or `apply` methods nor keep it past the save, unless the type is immutable.
         */
        fun cacheAggregatesForWriting(aggregateType: Class<*>): Builder { cachedAggregateTypes.add(aggregateType); return this }

        /**
         * [cacheAggregatesForWriting], with at most [sizeLimit] aggregates kept (1,000 unless set). There is one cache for
         * every type that opted in, so the limit is of all of them together, and the last one given holds. It is not
         * used with a cache of the application's own.
         */
        fun cacheAggregatesForWriting(aggregateType: Class<*>, sizeLimit: Int): Builder {
            require(sizeLimit > 0) { "The size limit of the aggregate write cache must be at least 1, and it is $sizeLimit" }
            aggregateWriteCacheSizeLimit = sizeLimit
            return cacheAggregatesForWriting(aggregateType)
        }

        /** Keep the aggregates of the types that opted in in [value] and not in a cache the store builds. Null for the store's own. */
        fun aggregateWriteCache(value: AggregateWriteCache?): Builder { aggregateWriteCache = value; return this }
        /** Marten's `Events.UseMandatoryStreamTypeDeclaration`: every new stream names its stream type. Off by default. */
        fun useMandatoryStreamTypeDeclaration(value: Boolean): Builder { useMandatoryStreamTypeDeclaration = value; return this }

        /**
         * Marten's `Events.AppendMode`: `QUICK_WITH_SERVER_TIMESTAMPS` (the default) or `QUICK`. `RICH` is refused:
         * there is no rich append on the JVM.
         */
        fun appendMode(value: EventAppendMode): Builder {
            require(value != EventAppendMode.RICH) {
                "Rich append is not supported on the JVM: use EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS (the default) or EventAppendMode.QUICK"
            }
            appendMode = value
            return this
        }

        /** Marten's `Events.UseExclusiveLockOnConcurrentAppends`: lock a stream's row `for update` while appending. Off by default. */
        fun useExclusiveLockOnConcurrentAppends(value: Boolean): Builder { useExclusiveLockOnConcurrentAppends = value; return this }

        /**
         * Register an event type: Marten's `Events.AddEventType`. A sealed type registers what it permits. The type
         * is named by the [namingStyle] in force at this call, as in Marten.
         */
        fun addEventType(eventType: Class<*>): Builder {
            if (eventTypes.add(eventType)) eventTypeNamingStyles[eventType] = namingStyle
            return this
        }

        /** Register several event types: Marten's `Events.AddEventTypes`. */
        fun addEventTypes(types: Collection<Class<*>>): Builder { types.forEach { addEventType(it) }; return this }

        /**
         * Store [eventType] under [alias] in the `type` column, whatever its class is called: Marten's
         * `Events.MapEventType`. The alias is what another runtime reads the event by.
         */
        fun mapEventType(eventType: Class<*>, alias: String): Builder {
            require(alias.isNotEmpty()) { "An event type alias cannot be empty" }
            addEventType(eventType)
            eventTypeAliases[eventType] = alias
            return this
        }

        /**
         * Store [eventType] under its own event type name with [suffix] after an underscore: Marten's
         * `MapEventTypeWithNameSuffix<T>(suffix)`. The name is the classic one (`order_placed_v2` for a suffix `v2`),
         * whatever [namingStyle] is, as in Marten.
         */
        fun mapEventTypeWithNameSuffix(eventType: Class<*>, suffix: String): Builder =
            mapEventType(eventType, EventTypeNames.withSuffix(eventType, suffix))

        /** As above, over a name given here: Marten's `MapEventTypeWithNameSuffix<T>(eventTypeName, suffix)`. */
        fun mapEventTypeWithNameSuffix(eventType: Class<*>, eventTypeName: String, suffix: String): Builder =
            mapEventType(eventType, EventTypeNames.withSuffix(eventTypeName, suffix))

        /**
         * Store [eventType] under its own event type name with `_v<schemaVersion>` after it: Marten's
         * `MapEventTypeWithSchemaVersion<T>(schemaVersion)`.
         */
        fun mapEventTypeWithSchemaVersion(eventType: Class<*>, schemaVersion: Int): Builder {
            require(schemaVersion >= 0) { "A schema version cannot be negative" }
            return mapEventType(eventType, EventTypeNames.withSchemaVersion(eventType, schemaVersion))
        }

        /** As above, over a name given here: Marten's `MapEventTypeWithSchemaVersion<T>(eventTypeName, schemaVersion)`. */
        fun mapEventTypeWithSchemaVersion(eventType: Class<*>, eventTypeName: String, schemaVersion: Int): Builder {
            require(schemaVersion >= 0) { "A schema version cannot be negative" }
            return mapEventType(eventType, EventTypeNames.withSchemaVersion(eventTypeName, schemaVersion))
        }

        /**
         * How an event type's alias is derived from its class: Marten's `Events.EventNamingStyle`. A type given an
         * alias with [mapEventType] keeps it. **Set it before the event types are registered:** as in Marten, which
         * names a type where it is added, a type registered before this call keeps the name of the style that was
         * in force then. A type first seen at an append is named by the style the store was built with.
         */
        fun namingStyle(value: EventNamingStyle): Builder { namingStyle = value; return this }

        /**
         * Leave the index [indexName] on the event store's tables alone in a migration: Marten's
         * `Events.IgnoreIndex`. For an index made outside the store, which a migration would otherwise drop. Naming
         * the same index twice is naming it once.
         */
        fun ignoreIndex(indexName: String): Builder {
            require(indexName.isNotBlank()) { "Index name must be supplied" }
            ignoredIndexes.add(indexName)
            return this
        }

        /**
         * Declare [type] as a stream id type of the application's own: a type wrapping exactly one `UUID` or one
         * `String`, whichever names this store's streams. Checked when the store is built: a type that wraps
         * anything else, or the other kind, or that is also an event type, is refused.
         */
        fun streamIdType(type: Class<*>): Builder { streamIdTypes.add(type); return this }

        /**
         * Register a type that events are tagged with: Marten's `Events.RegisterTagType<TTag>()`. It wraps one
         * `String`, `UUID`, `int`, `long`, `short` or `LocalDate`: a record with one component, or a class with one
         * field, a Kotlin value class among them. Its table is named for the class (`StudentId`:
         * `mt_event_tag_student_id`). The first registration of a type is the one that holds.
         */
        fun registerTagType(tagType: Class<*>): Builder { tagTypes.registerTagType(tagType); return this }

        /** As above, with [configure] to name the type's aggregate or make it a stream identity. */
        fun registerTagType(tagType: Class<*>, configure: Consumer<TagTypeRegistration>): Builder {
            configure.accept(tagTypes.registerTagType(tagType))
            return this
        }

        /** As above, with the table named `mt_event_tag_<tableSuffix>`: Marten's `RegisterTagType<TTag>(tableSuffix)`. */
        fun registerTagType(tagType: Class<*>, tableSuffix: String): Builder { tagTypes.registerTagType(tagType, tableSuffix); return this }

        fun registerTagType(tagType: Class<*>, tableSuffix: String, configure: Consumer<TagTypeRegistration>): Builder {
            configure.accept(tagTypes.registerTagType(tagType, tableSuffix))
            return this
        }

        /**
         * Register a tag type of any shape, whose value [unwrapper] reads: Marten's
         * `RegisterTagType<TTag, TInner>(unwrapper)`. A tag of a type that does not wrap exactly that value is written
         * and queried by, and cannot be read back.
         */
        fun <TAG : Any, V : Any> registerTagType(tagType: Class<TAG>, valueType: Class<V>, unwrapper: Function<in TAG, out V?>): Builder {
            tagTypes.registerTagType(tagType, valueType, unwrapper)
            return this
        }

        fun <TAG : Any, V : Any> registerTagType(tagType: Class<TAG>, valueType: Class<V>, unwrapper: Function<in TAG, out V?>, tableSuffix: String): Builder {
            tagTypes.registerTagType(tagType, valueType, unwrapper, tableSuffix)
            return this
        }

        fun <TAG : Any, V : Any> registerTagType(
            tagType: Class<TAG>, valueType: Class<V>, unwrapper: Function<in TAG, out V?>, tableSuffix: String, configure: Consumer<TagTypeRegistration>,
        ): Builder {
            configure.accept(tagTypes.registerTagType(tagType, valueType, unwrapper, tableSuffix))
            return this
        }

        /** Marten's `Events.AutoDiscoverTagTypes`: register the tag types the store finds by itself. On by default. */
        fun autoDiscoverTagTypes(value: Boolean): Builder { autoDiscoverTagTypes = value; return this }

        /** Marten's `Events.DcbConflictScope`. [DcbConflictScope.TAG_VALUE_AND_EVENT_TYPE] unless set. */
        fun dcbConflictScope(value: DcbConflictScope): Builder { dcbConflictScope = value; return this }

        /**
         * Tag every event of [eventType], or of a class that extends or implements it, with what [rule] returns: Marten's
         * `Events.TagWith<TEvent>(rule)`. A null return leaves the event untagged, and a tag type the event has already
         * is left alone. The tag's type has to be a registered one.
         */
        fun <E : Any> tagWith(eventType: Class<E>, rule: Function<in E, out Any?>): Builder { tagTypes.tagWith(eventType, rule); return this }

        /** As above, and says which type of tag the rule makes: Marten's `Events.TagWith<TEvent, TTag>(rule)`. */
        fun <E : Any, TAG : Any> tagWith(eventType: Class<E>, tagType: Class<TAG>, rule: Function<in E, out TAG?>): Builder {
            tagTypes.tagWith(eventType, tagType, rule)
            return this
        }

        /** One rule that makes every tag of every event: Marten's `Events.TagEventsBy(tagger)`. Null or nothing for none. */
        fun tagEventsBy(tagger: Function<Any, out Iterable<*>?>): Builder { tagTypes.tagEventsBy(tagger); return this }

        /** The clock that stamps events: Marten's `Events.TimeProvider`. The system's UTC clock unless set. */
        fun clock(value: Clock): Builder { clock = value; return this }

        internal fun build(storeSchema: String): EventStoreOptions = EventStoreOptions(this, storeSchema)
    }
}

/**
 * Which optional metadata an event carries: Marten's `MetadataConfig`. The columns exist in `mt_events` either way;
 * a flag decides whether the append writes them, and so the parameters of `mt_quick_append_events`.
 */
class EventMetadataOptions internal constructor(
    val correlationIdEnabled: Boolean,
    val causationIdEnabled: Boolean,
    val headersEnabled: Boolean,
    val userNameEnabled: Boolean,
) {
    override fun toString(): String =
        "EventMetadataOptions(correlationId=$correlationIdEnabled, causationId=$causationIdEnabled, headers=$headersEnabled, userName=$userNameEnabled)"
}

/** The named write retry rule sets. There is no user-supplied classifier or predicate. */
enum class WriteRetryRuleSet(internal val rules: WriteRetryRules) {
    /**
     * Retry wherever the JVM can prove an attempt left nothing behind: also a connection that could not be acquired,
     * and one that died before the commit was sent. The default. It needs the server to end an abandoned session
     * (see [StartupChecks]).
     */
    BEYOND_MARTEN(WriteRetryRules.BeyondMarten),

    /** Exactly what Marten on .NET retries. */
    MARTEN_PARITY(WriteRetryRules.MartenParity),
}

/**
 * Retries and re-runs: numbers and a named rule set, nothing else. No Polly-style pipeline, no Resilience4j or Spring
 * Retry hook. Batch replay and stale-snapshot replay are test-only controls and have no setting here.
 */
class ResilienceOptions private constructor(b: Builder) {
    /** Attempts at opening a read, the first included: Marten's 3 retries. A timeout is never retried. */
    val readMaxAttempts: Int = b.readMaxAttempts

    /** The delay before the first read retry, doubled for each one after: Marten's 50 ms. */
    val readRetryBaseDelay: Duration = b.readRetryBaseDelay

    /** Attempts at a write, the first included. */
    val writeMaxAttempts: Int = b.writeMaxAttempts

    /** The delay before the first write retry, doubled for each one after. */
    val writeRetryBaseDelay: Duration = b.writeRetryBaseDelay

    /** Which failed writes are retried. A session on a Spring-managed transaction always uses [WriteRetryRuleSet.MARTEN_PARITY]. */
    val writeRetryRules: WriteRetryRuleSet = b.writeRetryRules

    /** Re-run a command handler from a fresh read after an optimistic version conflict. On by default. */
    val conflictRerunEnabled: Boolean = b.conflictRerunEnabled

    /** Attempts at a command, the first included, when conflicts are re-run. */
    val conflictRerunMaxAttempts: Int = b.conflictRerunMaxAttempts

    /** The back-off base between conflict re-runs: uniform random up to this, doubled per attempt, capped at 50 ms. */
    val conflictRerunBaseDelay: Duration = b.conflictRerunBaseDelay

    /** The policy of the read retry loop. */
    fun readRetryPolicy(): RetryPolicy = RetryPolicy(readMaxAttempts, readRetryBaseDelay.toMillis(), writeRetryRules.rules)

    /** The policy of the write retry loop. */
    fun writeRetryPolicy(): RetryPolicy = RetryPolicy(writeMaxAttempts, writeRetryBaseDelay.toMillis(), writeRetryRules.rules)

    /** The command pipeline's settings: conflict re-runs with their attempts and back-off, or [writeMaxAttempts] without them. */
    fun pipelineOptions(): PipelineOptions = PipelineOptions.builder()
        .rerunOnConflict(conflictRerunEnabled)
        .maxAttempts(if (conflictRerunEnabled) conflictRerunMaxAttempts else writeMaxAttempts)
        .conflictBaseDelayMs(conflictRerunBaseDelay.toMillis())
        .build()

    internal fun toBuilder(): Builder = Builder()
        .readMaxAttempts(readMaxAttempts).readRetryBaseDelay(readRetryBaseDelay)
        .writeMaxAttempts(writeMaxAttempts).writeRetryBaseDelay(writeRetryBaseDelay).writeRetryRules(writeRetryRules)
        .conflictRerunEnabled(conflictRerunEnabled).conflictRerunMaxAttempts(conflictRerunMaxAttempts)
        .conflictRerunBaseDelay(conflictRerunBaseDelay)

    override fun toString(): String =
        "ResilienceOptions(readMaxAttempts=$readMaxAttempts, writeMaxAttempts=$writeMaxAttempts, writeRetryRules=$writeRetryRules, " +
            "conflictRerunEnabled=$conflictRerunEnabled, conflictRerunMaxAttempts=$conflictRerunMaxAttempts)"

    class Builder internal constructor() {
        internal var readMaxAttempts: Int = 4
        internal var readRetryBaseDelay: Duration = Duration.ofMillis(50)
        internal var writeMaxAttempts: Int = 4
        internal var writeRetryBaseDelay: Duration = Duration.ofMillis(50)
        internal var writeRetryRules: WriteRetryRuleSet = WriteRetryRuleSet.BEYOND_MARTEN
        internal var conflictRerunEnabled: Boolean = true
        internal var conflictRerunMaxAttempts: Int = 12
        internal var conflictRerunBaseDelay: Duration = Duration.ofMillis(2)

        fun readMaxAttempts(value: Int): Builder { readMaxAttempts = attempts(value, "readMaxAttempts"); return this }
        fun readRetryBaseDelay(value: Duration): Builder { readRetryBaseDelay = delay(value, "readRetryBaseDelay"); return this }
        fun writeMaxAttempts(value: Int): Builder { writeMaxAttempts = attempts(value, "writeMaxAttempts"); return this }
        fun writeRetryBaseDelay(value: Duration): Builder { writeRetryBaseDelay = delay(value, "writeRetryBaseDelay"); return this }
        fun writeRetryRules(value: WriteRetryRuleSet): Builder { writeRetryRules = value; return this }
        fun conflictRerunEnabled(value: Boolean): Builder { conflictRerunEnabled = value; return this }
        fun conflictRerunMaxAttempts(value: Int): Builder { conflictRerunMaxAttempts = attempts(value, "conflictRerunMaxAttempts"); return this }
        fun conflictRerunBaseDelay(value: Duration): Builder { conflictRerunBaseDelay = delay(value, "conflictRerunBaseDelay"); return this }

        internal fun build(): ResilienceOptions = ResilienceOptions(this)

        private fun attempts(value: Int, name: String): Int {
            require(value >= 1) { "$name must be at least 1" }
            return value
        }

        private fun delay(value: Duration, name: String): Duration {
            require(!value.isNegative) { "$name must not be negative" }
            return value
        }
    }
}

/** `events.registerTagType<StudentId>("student")`. */
inline fun <reified TAG : Any> EventStoreOptions.Builder.registerTagType(tableSuffix: String): EventStoreOptions.Builder =
    registerTagType(TAG::class.java, tableSuffix)

/** `events.registerTagType<StudentId>()`, with the table named for the class. */
inline fun <reified TAG : Any> EventStoreOptions.Builder.registerTagType(): EventStoreOptions.Builder = registerTagType(TAG::class.java)

/** `events.tagWith<InvoiceEvent, InvoiceId> { InvoiceId(it.invoice) }`. */
inline fun <reified E : Any, reified TAG : Any> EventStoreOptions.Builder.tagWith(noinline rule: (E) -> TAG?): EventStoreOptions.Builder =
    tagWith(E::class.java, TAG::class.java, rule)
