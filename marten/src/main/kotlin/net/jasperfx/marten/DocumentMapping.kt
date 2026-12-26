package net.jasperfx.marten

import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.daemon.AggregationScope
import net.jasperfx.marten.storage.DocumentIdentity
import net.jasperfx.marten.storage.DocumentMember
import net.jasperfx.marten.storage.DocumentMembers
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.tables.IndexMethod
import net.jasperfx.weasel.tables.indexes.FullTextIndexDefinition
import net.jasperfx.projections.AggregateProjection
import java.lang.reflect.Modifier
import java.time.Instant
import java.time.OffsetDateTime
import java.util.EnumMap
import java.util.UUID
import java.util.function.Consumer

/**
 * How one document type is stored: Marten's `DocumentMapping`, cut down to what the first step of document storage
 * needs (#34). Immutable. A type gets one of these when the application registers it
 * ([StoreOptions.Builder.registerDocumentType], [StoreOptions.Builder.document]) or the first time a session uses
 * the type. Nothing is found by scanning the classpath.
 *
 * A mapping's settings come from three places, each winning over the one before (#36), which is Marten's order:
 * the store's policies ([DocumentPolicy], [StoreOptions.Builder.forAllDocuments]), the one added last first, so of
 * two policies that set the same value the one added first wins; the annotations on the document class
 * ([DocumentAlias], [DatabaseSchemaName], [MultiTenanted], [SingleTenanted], [UseOptimisticConcurrency],
 * [SoftDeleted], [HiloSequence]) and on its members ([Version] and the metadata annotations, [LastModifiedMetadata] and the rest);
 * and what the application set for the type with [StoreOptions.Builder.document].
 *
 * A document hierarchy (#37) is one mapping: the root's, with its sub-classes ([Builder.addSubClass]) stored in the
 * root's table and told apart by `mt_doc_type`. A sub-class has no mapping of its own.
 *
 * The database names are Marten's, so a .NET store can share the table: `mt_doc_<alias>` in the store's schema, the
 * alias being the type's simple name in lower case (a nested type's is `<outer>_<inner>`).
 *
 * Binary compatibility (#10): a new setting is a new [Builder] member and a new property here.
 */
class DocumentMapping<T : Any> private constructor(b: Builder<T>, private val explicit: Builder<T>, storeSchema: String) {
    val documentType: Class<T> = b.documentType

    /** The name the table is derived from: Marten's `Alias`. Lower case. */
    val alias: String = versioned(b.alias ?: defaultAlias(b.documentType), b.projectionVersion)

    /** The schema of the table; the store's own unless set: Marten's `DatabaseSchemaName`. */
    val databaseSchemaName: String = b.databaseSchemaName ?: storeSchema

    /** `<schema>.mt_doc_<alias>`: Marten's `TableName`. */
    val tableName: DbObjectName = DbObjectName(Identifier.of(databaseSchemaName), Identifier.of(TABLE_PREFIX + alias))

    /**
     * `mt_version` as a `bigint` revision that goes up by one on every write, in place of the Guid version: Marten's
     * `UseNumericRevisions`. The shape a projected snapshot is stored in.
     */
    val useNumericRevisions: Boolean

    /**
     * A write goes through only while the stored Guid version is the one the session expects: Marten's
     * `UseOptimisticConcurrency`. Never together with [useNumericRevisions].
     */
    val useOptimisticConcurrency: Boolean

    /**
     * The member the version is read into and written back onto, or null: Marten's `Metadata.Version.Member` (a
     * `UUID`) and `Metadata.Revision.Member` (an `int` or a `long`).
     */
    internal val version: DocumentMember?

    /** The name of the member that holds the version, or null when no member does. */
    val versionMember: String? get() = version?.name

    /**
     * True when the numeric revision is an `int` member: `mt_version` is then an `integer` column, as for Marten's
     * `IRevisioned`. Any other numeric revision is a `bigint`.
     */
    internal val revisionIsInt: Boolean

    /**
     * True when a write with no revision of its own takes the version of the stream of the document's id: Marten's
     * `UseVersionFromMatchingStream`, which its `ProjectionDocumentPolicy` sets on the snapshot of a single-stream
     * projection. Only with numeric revisions.
     */
    internal val versionFromMatchingStream: Boolean

    /**
     * The member a snapshot's version is written to when it maps no revision member of its own: Marten's
     * `StreamVersionMember` (marten#6230), found by JasperFx's rule. A load and a write that went through give it
     * `mt_version`; no write reads it.
     */
    internal val streamVersionMember: DocumentMember?

    init {
        // Marten's validation of a projection's document: its numeric revisions are the projection's own
        if (b.projectionTarget && b.useOptimisticConcurrency == true) throw InvalidDocumentException(
            "${b.documentType.name} is the target document of a projection, and projection targets always use numeric revisions: the " +
                "projection writes the stream's version into mt_version. It cannot also be stored with optimistic concurrency on a Guid " +
                "version. Remove that setting (useOptimisticConcurrency, @UseOptimisticConcurrency or a UUID version member) for this type")
        val member = b.versionMember?.let {
            DocumentMembers.named(b.documentType, it)
                ?: throw InvalidDocumentException("${b.documentType.name} has no member '$it' to hold its version")
        }
        var numeric = b.useNumericRevisions ?: false
        var optimistic = b.useOptimisticConcurrency ?: false
        var int = false
        if (member != null) {
            val described = "${b.documentType.name}.${member.name}"
            when (DocumentMembers.box(member.type)) {
                UUID::class.java -> {
                    if (b.useNumericRevisions == true) throw InvalidDocumentException(
                        "$described is a UUID, the Guid version of optimistic concurrency, and the type is set to numeric revisions. " +
                            "Choose one: a numeric revision is held in an int or a long member")
                    optimistic = true
                    numeric = false
                }
                Int::class.javaObjectType, Long::class.javaObjectType -> {
                    if (b.useOptimisticConcurrency == true) throw InvalidDocumentException(
                        "$described is a ${member.type.simpleName}, a numeric revision, and the type is set to optimistic concurrency on its " +
                            "Guid version. Choose one: a Guid version is held in a UUID member")
                    numeric = true
                    optimistic = false
                    int = DocumentMembers.box(member.type) == Int::class.javaObjectType
                }
                else -> throw InvalidDocumentException(
                    "$described is a ${member.type.name}, which cannot hold a version: a version member is a UUID (optimistic concurrency) " +
                        "or an int or a long (numeric revisions)")
            }
        }
        if (numeric && optimistic) throw InvalidDocumentException(
            "${b.documentType.name} cannot be stored with numeric revisions and with optimistic concurrency on a Guid version. Choose one or the other")
        useNumericRevisions = numeric
        useOptimisticConcurrency = optimistic
        versionFromMatchingStream = b.versionFromMatchingStream && numeric
        streamVersionMember = if (versionFromMatchingStream && member == null) DocumentMembers.aggregateVersion(b.documentType) else null
        version = member
        revisionIsInt = int
    }

    /**
     * Single, or conjoined: a `tenant_id` column that leads the primary key, so the same id is a different document
     * in each tenant. Marten's `MultiTenanted()`.
     */
    val tenancyStyle: TenancyStyle = b.tenancyStyle ?: TenancyStyle.SINGLE

    internal val identity: DocumentIdentity<T> = DocumentIdentity.resolve(b.documentType, b.idMember)

    /** True when the id is an `int`, a `long` or a type wrapping one, and so drawn from a HiLo sequence (#38). */
    val hasNumericId: Boolean get() = identity.columnType.isNumeric

    /**
     * The HiLo settings of this type's numeric id, or null when it takes the store's
     * ([StoreOptions.hiloSequenceDefaults]): Marten's `HiloSettings` on the mapping. They replace the store's as a
     * whole. Always null for a type whose id is not numeric.
     */
    val hiloSettings: HiloSettings?

    init {
        val numeric = identity.columnType.isNumeric
        // Marten refuses HiLo settings on a mapping whose id is not numeric. A policy speaks to every type, so what a
        // policy set is left out for the types it does not apply to; what the type itself asked for is refused.
        if (b.hilo != null && !numeric && !b.hiloFromPolicy) throw InvalidDocumentException(
            "${b.documentType.name} has HiLo settings, and its id '${identity.memberName}' is a ${identity.declaredType.simpleName}: " +
                "only an int or a long id is drawn from a HiLo sequence")
        hiloSettings = if (numeric) b.hilo else null
    }

    /** What `delete` does to a row of this type: Marten's `DeleteStyle`. */
    val deleteStyle: DeleteStyle = b.deleteStyle ?: DeleteStyle.REMOVE

    /**
     * True when a soft-deleted type has Marten's index on `mt_deleted_at` for the deleted rows: `SoftDeletedWithIndex`.
     * Always false for a type that is not soft-deleted, which has no such column: a mapping that turns the soft
     * delete of an annotated class off turns its index off with it.
     */
    val deletedAtIndexed: Boolean = deleteStyle == DeleteStyle.SOFT_DELETE && b.deletedAtIndexed ?: false

    /** What [Builder.softDeletedWithIndex] was given to configure the index on `mt_deleted_at` with, or null. */
    internal val deletedAtIndex: Consumer<DocumentIndex>? = if (deletedAtIndexed) b.deletedAtIndex else null

    /**
     * True when every computed index of this type leads with `tenant_id`: Marten's `StartIndexesByTenantId`, off by
     * default.
     */
    val startIndexesByTenantId: Boolean = b.startIndexesByTenantId ?: false

    /** The indexes on this type's table that a schema comparison leaves alone, by name: Marten's `IgnoredIndexes`. */
    val ignoredIndexes: List<String> = java.util.List.copyOf(b.ignoredIndexes)

    /**
     * The indexes declared for this type, in the order they were declared: a policy's, the annotations', the
     * application's own. The store turns them into index definitions when it builds the table, which is where a
     * member path is checked.
     */
    internal val indexDeclarations: List<IndexDeclaration> = java.util.List.copyOf(b.indexes)

    /** The classes stored in this type's table beside it, in the order they were added: Marten's `SubClasses`. */
    val subClasses: List<SubClassMapping> = subClassesOf(b)

    /**
     * True when the table holds more than one class and so has an `mt_doc_type` column: the type has sub-classes, or
     * is abstract or an interface. Marten's `IsHierarchy()`.
     */
    val isHierarchy: Boolean =
        subClasses.isNotEmpty() || Modifier.isAbstract(b.documentType.modifiers) || b.documentType.isInterface

    private val enabled: EnumMap<MetadataColumn, Boolean> = EnumMap(MetadataColumn::class.java)
    private val members: EnumMap<MetadataColumn, DocumentMember> = EnumMap(MetadataColumn::class.java)

    init {
        val conjoined = tenancyStyle == TenancyStyle.CONJOINED
        val softDeleted = deleteStyle == DeleteStyle.SOFT_DELETE
        for (column in MetadataColumn.entries) {
            if (column == MetadataColumn.VERSION) continue
            val name = b.metadataMembers[column] ?: continue
            val member = DocumentMembers.named(b.documentType, name) ?: throw InvalidDocumentException(
                "${b.documentType.name} has no member '$name' to map ${column.columnName} to")
            val type = DocumentMembers.box(member.type)
            val fits = when (column.kind) {
                MetadataKind.TIMESTAMP -> type == Instant::class.java || type == OffsetDateTime::class.java
                MetadataKind.STRING -> type == String::class.java
                MetadataKind.BOOLEAN -> type == Boolean::class.javaObjectType
                MetadataKind.HEADERS -> Map::class.java.isAssignableFrom(type)
                MetadataKind.VERSION, MetadataKind.NONE -> false
            }
            if (!fits) throw InvalidDocumentException(
                "${b.documentType.name}.${member.name} is a ${member.type.name}, which cannot hold ${column.columnName}: that takes " +
                    when (column.kind) {
                        MetadataKind.TIMESTAMP -> "an Instant or an OffsetDateTime"
                        MetadataKind.STRING -> "a String"
                        MetadataKind.BOOLEAN -> "a boolean"
                        else -> "a Map"
                    })
            when (column) {
                MetadataColumn.TENANT_ID -> if (!conjoined) throw InvalidDocumentException(
                    "${b.documentType.name} must be multi-tenanted (conjoined tenancy) to map its tenant id to ${member.name}")
                MetadataColumn.DOCUMENT_TYPE -> if (!isHierarchy) throw InvalidDocumentException(
                    "${b.documentType.name} must be part of a document hierarchy to map its document type to ${member.name}")
                MetadataColumn.SOFT_DELETED, MetadataColumn.SOFT_DELETED_AT -> if (!softDeleted) throw InvalidDocumentException(
                    "${b.documentType.name} must be soft-deleted to map ${column.columnName} to ${member.name}")
                else -> {}
            }
            members[column] = member
        }
        (version ?: streamVersionMember)?.let { members[MetadataColumn.VERSION] = it }
        for (column in MetadataColumn.entries) {
            enabled[column] = when (column) {
                // a guarded type keeps its version, whatever was switched off
                MetadataColumn.VERSION -> useNumericRevisions || useOptimisticConcurrency || b.metadataEnabled[column] ?: true
                MetadataColumn.TENANT_ID -> conjoined
                MetadataColumn.DOCUMENT_TYPE -> isHierarchy
                MetadataColumn.SOFT_DELETED, MetadataColumn.SOFT_DELETED_AT -> softDeleted
                // marten#6187: an index on mt_created_at turns the column on
                MetadataColumn.CREATED_AT -> members.containsKey(column) || indexDeclarations.any { it is IndexDeclaration.OnColumn && it.column == column } ||
                    b.metadataEnabled[column] ?: column.onByDefault
                else -> members.containsKey(column) || b.metadataEnabled[column] ?: column.onByDefault
            }
        }
    }

    init {
        // Marten adds the index whatever the column's state and fails in the migration; here the mapping says so
        if (enabled[MetadataColumn.LAST_MODIFIED] != true && indexDeclarations.any { it is IndexDeclaration.OnColumn && it.column == MetadataColumn.LAST_MODIFIED }) {
            throw InvalidDocumentException(
                "${b.documentType.name} has an index on mt_last_modified, and that column is switched off for it. Keep the column, or drop the index")
        }
    }

    /** True when the table has [column]. */
    fun hasMetadata(column: MetadataColumn): Boolean = enabled[column] == true

    /** The name of the member a load reads [column] into, or null. */
    fun metadataMember(column: MetadataColumn): String? = members[column]?.name

    internal fun member(column: MetadataColumn): DocumentMember? = members[column]

    /**
     * What `mt_doc_type` holds for a document of [type]: `BASE` for this mapping's own type, the sub-class's alias
     * otherwise. Marten's `AliasFor`.
     */
    fun aliasFor(type: Class<*>): String {
        if (type == documentType) return BASE_ALIAS
        for (i in subClasses.indices) if (subClasses[i].documentType == type) return subClasses[i].alias
        throw IllegalArgumentException("Unknown subclass type ${type.name} for the document hierarchy of ${documentType.name}")
    }

    /** The class of a document whose `mt_doc_type` is [alias]: Marten's `TypeFor`. */
    @Suppress("UNCHECKED_CAST")
    fun typeFor(alias: String): Class<out T> {
        if (alias == BASE_ALIAS) return documentType
        for (i in subClasses.indices) if (subClasses[i].alias.equals(alias, ignoreCase = true)) return subClasses[i].documentType as Class<out T>
        throw IllegalArgumentException("No subclass in the document hierarchy of ${documentType.name} has the alias it was stored under")
    }

    /** The name of the member holding the document's id. */
    val idMember: String get() = identity.memberName

    /** The id member's declared type: `UUID`, `String`, `LocalDate`, `Integer`, `Long`, or a type wrapping one of them. */
    val idType: Class<*> get() = identity.declaredType

    /** What the application set for this type, without what policies and annotations added: they are applied again. */
    internal fun toBuilder(): Builder<T> = Builder(documentType).also { it.overlay(explicit) }

    override fun toString(): String =
        "DocumentMapping(${documentType.name}, table=${tableName.qualifiedName}, id=$idMember: ${idType.simpleName}, " +
            "useNumericRevisions=$useNumericRevisions, useOptimisticConcurrency=$useOptimisticConcurrency, hiloSettings=$hiloSettings, " +
            "versionMember=$versionMember, tenancyStyle=$tenancyStyle, deleteStyle=$deleteStyle, " +
            "subClasses=${subClasses.map { it.documentType.simpleName }})"

    /**
     * The settings of one document type. Every setting starts at Marten's default, and one that is never set stays
     * open to the store's policies and the type's annotations.
     */
    class Builder<T : Any> internal constructor(
        /** The document type these settings are for: what a [DocumentPolicy] decides by. */
        val documentType: Class<T>,
    ) {
        internal var alias: String? = null
        internal var databaseSchemaName: String? = null
        internal var idMember: String? = null
        internal var useNumericRevisions: Boolean? = null
        internal var useOptimisticConcurrency: Boolean? = null
        internal var versionMember: String? = null

        /** Set by the store for the document of a projection, never by the application: Marten's `ProjectionDocumentPolicy`. */
        internal var projectionTarget: Boolean = false
        /** The version of the projection that writes this type; above 1 it is part of the alias (#50). */
        internal var projectionVersion: Int = 1
        internal var versionFromMatchingStream: Boolean = false
        internal var tenancyStyle: TenancyStyle? = null
        internal var deleteStyle: DeleteStyle? = null
        internal var deletedAtIndexed: Boolean? = null
        internal var hilo: HiloSettings? = null
        // true while [hilo] is what a policy set: the mapping then leaves it out for a type with no numeric id
        internal var hiloFromPolicy: Boolean = false
        internal val metadataEnabled: EnumMap<MetadataColumn, Boolean> = EnumMap(MetadataColumn::class.java)
        internal val metadataMembers: EnumMap<MetadataColumn, String> = EnumMap(MetadataColumn::class.java)
        // the sub-classes in the order added, each with the alias it was given, or null for the default
        internal val subClasses: LinkedHashMap<Class<*>, String?> = LinkedHashMap()
        // the indexes in the order declared (#42): a policy's, then the annotations', then the application's own
        internal val indexes: ArrayList<IndexDeclaration> = ArrayList()
        internal val ignoredIndexes: LinkedHashSet<String> = LinkedHashSet()
        internal var startIndexesByTenantId: Boolean? = null
        internal var deletedAtIndex: Consumer<DocumentIndex>? = null

        /** The table becomes `mt_doc_<value>`. Lower-cased, as Marten does. */
        fun alias(value: String): Builder<T> {
            val lowered = value.trim().lowercase()
            Identifier.of(TABLE_PREFIX + lowered)
            alias = lowered
            return this
        }

        /** A schema for this document's table apart from the store's. Lower-cased, as Marten does. */
        fun databaseSchemaName(value: String): Builder<T> {
            databaseSchemaName = StoreOptions.schemaName(value)
            return this
        }

        /**
         * The member that holds the id, by name, when it is neither called `id` nor annotated
         * [net.jasperfx.projections.Identity]: a field, a record component, or a getter's property name.
         */
        fun identity(memberName: String): Builder<T> {
            require(memberName.isNotBlank()) { "The id member's name must not be blank" }
            idMember = memberName
            return this
        }

        /**
         * Store the type with numeric revisions: Marten's `UseNumericRevisions`. Turning them on turns optimistic
         * concurrency on the Guid version off, since the two share the `mt_version` column.
         */
        fun useNumericRevisions(value: Boolean): Builder<T> {
            useNumericRevisions = value
            if (value) useOptimisticConcurrency = false
            return this
        }

        /**
         * Guard every write of the type by its Guid version: Marten's `UseOptimisticConcurrency`. Turning it on turns
         * numeric revisions off, since the two share the `mt_version` column.
         */
        fun useOptimisticConcurrency(value: Boolean): Builder<T> {
            useOptimisticConcurrency = value
            if (value) useNumericRevisions = false
            return this
        }

        /**
         * The member that holds the version, by name, when it is not annotated [Version]: Marten's
         * `Metadata(m => m.Version.MapTo(...))` and `m.Revision.MapTo(...)`. A `UUID` member makes the type
         * optimistically concurrent; an `int` or a `long` member gives it numeric revisions. Either is set here, so
         * a setting made after this call can still change it, and one that contradicts the member's type is refused
         * when the mapping is built.
         */
        fun versionMember(memberName: String): Builder<T> {
            require(memberName.isNotBlank()) { "The version member's name must not be blank" }
            val member = DocumentMembers.named(documentType, memberName)
                ?: throw InvalidDocumentException("${documentType.name} has no member '$memberName' to hold its version")
            versionMember = member.name
            // the member's type says which kind of version it is; any other type is refused when the mapping is built
            when (DocumentMembers.box(member.type)) {
                UUID::class.java -> useOptimisticConcurrency(true)
                Int::class.javaObjectType, Long::class.javaObjectType -> useNumericRevisions(true)
            }
            return this
        }

        fun tenancyStyle(value: TenancyStyle): Builder<T> { tenancyStyle = value; return this }

        /** Conjoined tenancy: Marten's `MultiTenanted()`. */
        fun multiTenanted(): Builder<T> = tenancyStyle(TenancyStyle.CONJOINED)

        /** One table for every tenant: Marten's `SingleTenanted()`. The default; it undoes a policy for this type. */
        fun singleTenanted(): Builder<T> = tenancyStyle(TenancyStyle.SINGLE)

        fun deleteStyle(value: DeleteStyle): Builder<T> { deleteStyle = value; return this }

        /**
         * `delete` marks the row deleted and leaves it there: Marten's `SoftDeleted()`. The table gets `mt_deleted`
         * (indexed) and `mt_deleted_at`.
         */
        fun softDeleted(): Builder<T> = deleteStyle(DeleteStyle.SOFT_DELETE)

        /** [softDeleted], with Marten's index on `mt_deleted_at` for the deleted rows: `SoftDeletedWithIndex()`. */
        fun softDeletedWithIndex(): Builder<T> {
            deletedAtIndexed = true
            return softDeleted()
        }

        /**
         * [softDeletedWithIndex], with the index handed to [configure] before it is added: Marten's
         * `SoftDeletedWithIndex(configure)`. The index is over `mt_deleted_at` where `mt_deleted`.
         */
        fun softDeletedWithIndex(configure: Consumer<DocumentIndex>): Builder<T> {
            deletedAtIndex = configure
            return softDeletedWithIndex()
        }

        /**
         * An index on the member [memberPath] names, read out of the stored document with its type: Marten's
         * `Index(x => x.Member)`, a [ComputedIndex] (#42). The path is the member's name as the class declares it,
         * or the names down to a member of a nested object, separated by `.` (`address.city`); it is checked when
         * the store is built, and a member that does not exist or whose type cannot be indexed fails the store's
         * construction with an [InvalidDocumentException]. The index is named `<table>_idx_<member>`.
         */
        fun index(memberPath: String): Builder<T> = declareIndex(listOf(memberPath), null)

        /** [index], with the index handed to [configure]: its name, method, casing, sort order, predicate, uniqueness. */
        fun index(memberPath: String, configure: Consumer<ComputedIndex>): Builder<T> = declareIndex(listOf(memberPath), configure)

        /** One index over several members, in this order: Marten's `Index(x => new { x.A, x.B })`. */
        fun index(memberPaths: List<String>): Builder<T> = declareIndex(memberPaths, null)

        /** [index] over several members, with the index handed to [configure]. */
        fun index(memberPaths: List<String>, configure: Consumer<ComputedIndex>): Builder<T> = declareIndex(memberPaths, configure)

        private fun declareIndex(memberPaths: List<String>, configure: Consumer<ComputedIndex>?): Builder<T> {
            require(memberPaths.isNotEmpty()) { "An index on ${documentType.name} needs at least one member" }
            indexes.add(IndexDeclaration.Computed(java.util.List.copyOf(memberPaths), configure))
            return this
        }

        /**
         * A unique index over [memberPaths], across every tenant: Marten's `UniqueIndex(x => x.A, x => x.B)`, a
         * computed index named `<table>_uidx_<members>`. A write it refuses fails the save with a
         * `DocumentAlreadyExistsException`, as in Marten.
         */
        fun uniqueIndex(vararg memberPaths: String): Builder<T> =
            declareUnique(null, TenancyScope.GLOBAL, IndexMethod.BTREE, memberPaths.asList())

        /** [uniqueIndex] with its [tenancyScope]: [TenancyScope.PER_TENANT] is unique within a tenant. */
        fun uniqueIndex(tenancyScope: TenancyScope, vararg memberPaths: String): Builder<T> =
            declareUnique(null, tenancyScope, IndexMethod.BTREE, memberPaths.asList())

        /** [uniqueIndex] under the name [indexName]: Marten's `UniqueIndex("name", x => x.A)`. */
        fun uniqueIndexNamed(indexName: String, vararg memberPaths: String): Builder<T> =
            declareUnique(indexName, TenancyScope.GLOBAL, IndexMethod.BTREE, memberPaths.asList())

        /** [uniqueIndexNamed] with its [tenancyScope]: Marten's `UniqueIndex(indexType, indexName, tenancyScope, …)`. */
        fun uniqueIndexNamed(indexName: String, tenancyScope: TenancyScope, vararg memberPaths: String): Builder<T> =
            declareUnique(indexName, tenancyScope, IndexMethod.BTREE, memberPaths.asList())

        /**
         * [uniqueIndex] of the kind [indexType]: Marten's `UniqueIndex(UniqueIndexType.DuplicatedField, x => x.A)`.
         * [UniqueIndexType.DUPLICATED_FIELD] duplicates each member into its column ([duplicate]) and makes the
         * unique index over the columns, named `<table>_idx_<columns joined by _>`.
         */
        fun uniqueIndex(indexType: UniqueIndexType, vararg memberPaths: String): Builder<T> =
            declareUnique(null, TenancyScope.GLOBAL, IndexMethod.BTREE, memberPaths.asList(), indexType)

        /** [uniqueIndex] of the kind [indexType] with its [tenancyScope]: under [TenancyScope.PER_TENANT] `tenant_id` is the index's last column. */
        fun uniqueIndex(indexType: UniqueIndexType, tenancyScope: TenancyScope, vararg memberPaths: String): Builder<T> =
            declareUnique(null, tenancyScope, IndexMethod.BTREE, memberPaths.asList(), indexType)

        /** [uniqueIndexNamed] of the kind [indexType]: Marten's `UniqueIndex(indexType, "name", x => x.A)`. */
        fun uniqueIndexNamed(indexName: String, indexType: UniqueIndexType, vararg memberPaths: String): Builder<T> =
            declareUnique(indexName, TenancyScope.GLOBAL, IndexMethod.BTREE, memberPaths.asList(), indexType)

        /** [uniqueIndexNamed] of the kind [indexType] with its [tenancyScope]: Marten's `UniqueIndex(indexType, indexName, tenancyScope, …)`. */
        fun uniqueIndexNamed(indexName: String, indexType: UniqueIndexType, tenancyScope: TenancyScope, vararg memberPaths: String): Builder<T> =
            declareUnique(indexName, tenancyScope, IndexMethod.BTREE, memberPaths.asList(), indexType)

        internal fun declareUnique(
            indexName: String?,
            tenancyScope: TenancyScope,
            method: IndexMethod,
            memberPaths: List<String>,
            indexType: UniqueIndexType = UniqueIndexType.COMPUTED,
        ): Builder<T> {
            // Marten's message, for its InvalidOperationException
            require(memberPaths.isNotEmpty()) { "Unique index on ${documentType.name} requires at least one property/field" }
            indexes.add(IndexDeclaration.Unique(java.util.List.copyOf(memberPaths), indexName?.takeIf { it.isNotBlank() }, tenancyScope, method, indexType))
            return this
        }

        /**
         * Keep the member [memberPath] names in a column of its own beside the document, with an index on it:
         * Marten's `Duplicate(x => x.Member)`, a duplicated field (#42). Every write of a document fills the column
         * from the document: `store`, `insert`, `update`, bulk insert and a patch that touches the member.
         *
         * The path is the member's name as the class declares it, or the names down to a member of a nested object
         * (`address.city`), checked when the store is built. The column is named for the names the member is stored
         * under, split at their capitals and joined by `_` (`userName` is `user_name`), and its type is the one
         * Marten gives the member's .NET twin; `docs/marten/INDEXES.md` has the table. The index is named
         * `<table>_idx_<column>`.
         */
        fun duplicate(memberPath: String): Builder<T> = declareDuplicate(null, memberPath, null)

        /** [duplicate], with the column's type, its nullability and its index set through [configure]. */
        fun duplicate(memberPath: String, configure: Consumer<DuplicatedFieldOptions>): Builder<T> = declareDuplicate(null, memberPath, configure)

        /**
         * [duplicate] for a member of [subClass], a class of this type's hierarchy: Marten's `Duplicate<TSub>(x =>
         * x.Member)`. A row of another class of the hierarchy holds null in the column.
         */
        fun duplicate(subClass: Class<out T>, memberPath: String): Builder<T> = declareDuplicate(subClass, memberPath, null)

        /** [duplicate] for a member of [subClass], with its settings. */
        fun duplicate(subClass: Class<out T>, memberPath: String, configure: Consumer<DuplicatedFieldOptions>): Builder<T> =
            declareDuplicate(subClass, memberPath, configure)

        private fun declareDuplicate(subClass: Class<*>?, memberPath: String, configure: Consumer<DuplicatedFieldOptions>?): Builder<T> {
            require(memberPath.isNotBlank()) { "A duplicated field on ${documentType.name} needs a member" }
            val options = DuplicatedFieldOptions()
            configure?.accept(options)
            indexes.add(IndexDeclaration.Duplicate(subClass?.takeIf { it != documentType }, memberPath, options.pgType, options.notNull, true, options.index))
            return this
        }

        /**
         * The member holds the id of a document of [referenceType], and the database enforces it: Marten's
         * `ForeignKey<TReference>(x => x.Member)` (#42).
         *
         * The member is kept in a column of its own, as [duplicate] keeps it, unless it is the document's id, which
         * is its own column. The column gets a foreign key to the other type's table, named
         * `<table>_<column>_fkey`, and an index, named `<table>_idx_<column>`. When both types are stored with
         * conjoined tenancy the key is over `tenant_id` and the column: say [multiTenanted] before the key, as
         * Marten decides it where the key is declared. [referenceType] may be this type itself. It becomes a
         * document type of the store if it is not one already, and its table is created first.
         *
         * A session's writes are put in an order the keys allow: see `docs/marten/INDEXES.md`, "Foreign keys".
         */
        fun foreignKey(memberPath: String, referenceType: Class<*>): Builder<T> = declareForeignKey(memberPath, referenceType, null, null)

        /** [foreignKey], with the key's cascade actions and its name set through [configureKey]. */
        fun foreignKey(memberPath: String, referenceType: Class<*>, configureKey: Consumer<DocumentForeignKey>): Builder<T> =
            declareForeignKey(memberPath, referenceType, configureKey, null)

        /** [foreignKey], with the key set through [configureKey] and the column's index through [configureIndex]. Either may be null. */
        fun foreignKey(
            memberPath: String,
            referenceType: Class<*>,
            configureKey: Consumer<DocumentForeignKey>?,
            configureIndex: Consumer<DocumentIndex>?,
        ): Builder<T> = declareForeignKey(memberPath, referenceType, configureKey, configureIndex)

        private fun declareForeignKey(
            memberPath: String,
            referenceType: Class<*>,
            configureKey: Consumer<DocumentForeignKey>?,
            configureIndex: Consumer<DocumentIndex>?,
        ): Builder<T> {
            require(memberPath.isNotBlank()) { "A foreign key on ${documentType.name} needs a member" }
            indexes.add(IndexDeclaration.DocumentKey(memberPath, referenceType, configureKey, configureIndex, tenancyStyle?.let { it == TenancyStyle.CONJOINED }))
            return this
        }

        /**
         * The member holds a key of a row of a table that is not a document's: Marten's `ForeignKey(x => x.Member,
         * schemaName, tableName, columnName)`. The member is kept in a column of its own, with a foreign key named
         * `<table>_<column>_fkey` to [columnName] of that table and no index. [schemaName] null is this type's
         * schema. The store neither creates nor changes the other table: it has to be there before this type's.
         */
        fun foreignKey(memberPath: String, schemaName: String?, tableName: String, columnName: String): Builder<T> =
            declareExternalKey(memberPath, schemaName, tableName, columnName, null)

        /** [foreignKey] to a table that is not a document's, with the key's cascade actions and its name set through [configure]. */
        fun foreignKey(
            memberPath: String,
            schemaName: String?,
            tableName: String,
            columnName: String,
            configure: Consumer<net.jasperfx.weasel.tables.ForeignKey>,
        ): Builder<T> = declareExternalKey(memberPath, schemaName, tableName, columnName, configure)

        private fun declareExternalKey(
            memberPath: String,
            schemaName: String?,
            tableName: String,
            columnName: String,
            configure: Consumer<net.jasperfx.weasel.tables.ForeignKey>?,
        ): Builder<T> {
            require(memberPath.isNotBlank()) { "A foreign key on ${documentType.name} needs a member" }
            require(tableName.isNotBlank() && columnName.isNotBlank()) { "A foreign key on ${documentType.name} needs the table and the column it points at" }
            indexes.add(IndexDeclaration.ExternalKey(memberPath, schemaName?.takeIf { it.isNotBlank() }, tableName, columnName, configure))
            return this
        }

        /**
         * A GIN index on the whole document, with `jsonb_path_ops`: Marten's `GinIndexJsonData()`. It serves
         * containment (`data @> …`). Named `<table>_idx_data`.
         */
        fun ginIndexJsonData(): Builder<T> { indexes.add(IndexDeclaration.GinData(null)); return this }

        /** [ginIndexJsonData], with the index handed to [configure]. */
        fun ginIndexJsonData(configure: Consumer<DocumentIndex>): Builder<T> { indexes.add(IndexDeclaration.GinData(configure)); return this }

        /**
         * A GIN index on one member of the document, `(data -> 'children') jsonb_path_ops`: Marten's
         * `GinIndexJsonDataMember(x => x.Children)`. It serves containment against that member, which the index on
         * the whole document cannot. Named `<table>_idx_<stored names>_gin`.
         */
        fun ginIndexJsonDataMember(memberPath: String): Builder<T> { indexes.add(IndexDeclaration.GinMember(memberPath, null)); return this }

        /** [ginIndexJsonDataMember], with the index handed to [configure]. */
        fun ginIndexJsonDataMember(memberPath: String, configure: Consumer<DocumentIndex>): Builder<T> {
            indexes.add(IndexDeclaration.GinMember(memberPath, configure))
            return this
        }

        /**
         * A full-text index over the whole document, `to_tsvector('english', data)`: Marten's `FullTextIndex()`
         * (#42). Named `<table>_idx_fts`. The search operators that use it come with the query nodes.
         */
        fun fullTextIndex(): Builder<T> = fullTextIndex(FullTextIndexDefinition.DEFAULT_REG_CONFIG)

        /**
         * [fullTextIndex] under the PostgreSQL text search configuration [regConfig] (`italian`, `french`, …):
         * Marten's `FullTextIndex(regConfig)`. Named `<table>_<regConfig>_idx_fts` unless the configuration is
         * `english`. **The text is the configuration, not a member**: a member is indexed with a list,
         * `fullTextIndex(List.of("title"))`.
         */
        fun fullTextIndex(regConfig: String): Builder<T> {
            indexes.add(IndexDeclaration.FullText(regConfig, null, null, null))
            return this
        }

        /**
         * [fullTextIndex], with the index handed to [configure]: Marten's `FullTextIndex(index => …)`. The index is
         * weasel's [FullTextIndexDefinition]: `regConfig`, `named(…)` and `documentConfig`, which is **SQL**, the
         * text expression indexed, written by the application in its configuration.
         */
        fun fullTextIndex(configure: Consumer<FullTextIndexDefinition>): Builder<T> = fullTextIndex(FullTextIndexDefinition.DEFAULT_REG_CONFIG, configure)

        /** [fullTextIndex] under [regConfig], with the index handed to [configure]. */
        fun fullTextIndex(regConfig: String, configure: Consumer<FullTextIndexDefinition>): Builder<T> {
            indexes.add(IndexDeclaration.FullText(regConfig, null, null, configure))
            return this
        }

        /**
         * A full-text index over members of the document, their texts joined by a space: Marten's
         * `FullTextIndex(x => x.Title, x => x.Body)`. One member gives `to_tsvector('english', ((data ->> 'title')))`.
         * A full-text index is named after the table and the configuration, never after its members, so two such
         * indexes on one type need different configurations or a name ([AmbiguousFullTextIndexException]); the
         * same index declared twice is one index.
         */
        fun fullTextIndex(memberPaths: List<String>): Builder<T> = fullTextIndex(FullTextIndexDefinition.DEFAULT_REG_CONFIG, memberPaths)

        /** [fullTextIndex] over members, under the text search configuration [regConfig]: Marten's `FullTextIndex(regConfig, x => x.Title)`. */
        fun fullTextIndex(regConfig: String, memberPaths: List<String>): Builder<T> {
            require(memberPaths.isNotEmpty()) { "A full-text index over members needs at least one member" }
            indexes.add(IndexDeclaration.FullText(regConfig, java.util.List.copyOf(memberPaths), null, null))
            return this
        }

        /**
         * [fullTextIndex] over members, with the index handed to [configure]: Marten's
         * `FullTextIndex(index => …, x => x.Title)`. As in Marten the index is made under `english` first, so when
         * the type already has an index of that derived name over the same members, it is that index [configure]
         * is handed, and over other members the declaration is refused.
         */
        fun fullTextIndex(memberPaths: List<String>, configure: Consumer<FullTextIndexDefinition>): Builder<T> {
            require(memberPaths.isNotEmpty()) { "A full-text index over members needs at least one member" }
            indexes.add(IndexDeclaration.FullText(FullTextIndexDefinition.DEFAULT_REG_CONFIG, java.util.List.copyOf(memberPaths), null, configure))
            return this
        }

        /**
         * A full-text index over members that count differently in a ranking: Marten's `WeightedFullTextIndex`.
         * Each member's text is labelled with its weight, `setweight(to_tsvector('english', coalesce(data ->>
         * 'title', '')), 'A') || …`, so a match in a member at `A` ranks above one at `D`. It needs at least two
         * different weights, since a weight says something only next to another. Named as [fullTextIndex] names its
         * index.
         */
        fun weightedFullTextIndex(configure: Consumer<WeightedFullTextIndexExpression>): Builder<T> =
            weightedFullTextIndex(configure, FullTextIndexDefinition.DEFAULT_REG_CONFIG, null)

        /** [weightedFullTextIndex] under the text search configuration [regConfig]. */
        fun weightedFullTextIndex(configure: Consumer<WeightedFullTextIndexExpression>, regConfig: String): Builder<T> =
            weightedFullTextIndex(configure, regConfig, null)

        /**
         * [weightedFullTextIndex] under [regConfig], named [indexName]: lower-cased, with `mt_` put in front unless
         * it starts with it, as Marten names it.
         */
        fun weightedFullTextIndex(configure: Consumer<WeightedFullTextIndexExpression>, regConfig: String, indexName: String?): Builder<T> {
            val expression = WeightedFullTextIndexExpression()
            configure.accept(expression)
            // Marten's two refusals, with its messages
            require(expression.members.isNotEmpty()) { "A weighted full text index needs at least two members. Call weighted() to add them." }
            require(expression.members.map { it.second }.distinct().size > 1) {
                "A weighted full text index needs at least two DIFFERENT weights -- weighting expresses a relative ranking, so one weight, " +
                    "or the same weight on every member, ranks nothing. Use fullTextIndex() for an unweighted index."
            }
            RegConfigValidation.validate(regConfig)
            indexes.add(IndexDeclaration.WeightedFullText(java.util.List.copyOf(expression.members), regConfig, indexName?.takeIf { it.isNotEmpty() }))
            return this
        }

        /**
         * An index for searching a text member by its trigrams: Marten's `NgramIndex(x => x.Name)`. A GIN index over
         * `<schema>.mt_grams_vector(data ->> 'name', FALSE)`, named `<table>_idx_ngram_<member>`; the second
         * argument is the store's [StoreOptions.useNGramSearchWithUnaccent]. The same member declared twice is one
         * index.
         */
        fun ngramIndex(memberPath: String): Builder<T> {
            indexes.add(IndexDeclaration.Ngram(memberPath, null))
            return this
        }

        /** [ngramIndex], with the index handed to [configure]: Marten's `NgramIndex(index => …, x => x.Name)`. */
        fun ngramIndex(memberPath: String, configure: Consumer<NgramIndex>): Builder<T> {
            indexes.add(IndexDeclaration.Ngram(memberPath, configure))
            return this
        }

        /**
         * An ngram index over what [configure] says: Marten's `NgramIndex(index => …)`. Set [NgramIndex.dataConfig]
         * to the text expression to index, which is **SQL** written in configuration; left alone it is `data`, the
         * whole document, which `mt_grams_vector` does not take.
         */
        fun ngramIndex(configure: Consumer<NgramIndex>): Builder<T> {
            indexes.add(IndexDeclaration.Ngram(null, configure))
            return this
        }

        /** An index on `mt_last_modified`: Marten's `IndexLastModified()`. */
        fun indexLastModified(): Builder<T> = declareColumnIndex(MetadataColumn.LAST_MODIFIED, null)

        /** [indexLastModified], with the index handed to [configure]. */
        fun indexLastModified(configure: Consumer<DocumentIndex>): Builder<T> = declareColumnIndex(MetadataColumn.LAST_MODIFIED, configure)

        /** An index on `mt_created_at`, which turns that column on: Marten's `IndexCreatedAt()`. */
        fun indexCreatedAt(): Builder<T> = declareColumnIndex(MetadataColumn.CREATED_AT, null)

        /** [indexCreatedAt], with the index handed to [configure]. */
        fun indexCreatedAt(configure: Consumer<DocumentIndex>): Builder<T> = declareColumnIndex(MetadataColumn.CREATED_AT, configure)

        /** An index on `tenant_id`: Marten's `IndexTenantId()`. It does nothing for a type that is not multi-tenanted, as in Marten. */
        fun indexTenantId(): Builder<T> = declareColumnIndex(MetadataColumn.TENANT_ID, null)

        /** [indexTenantId], with the index handed to [configure]. */
        fun indexTenantId(configure: Consumer<DocumentIndex>): Builder<T> = declareColumnIndex(MetadataColumn.TENANT_ID, configure)

        private fun declareColumnIndex(column: MetadataColumn, configure: Consumer<DocumentIndex>?): Builder<T> {
            indexes.add(IndexDeclaration.OnColumn(column, configure))
            return this
        }

        /**
         * Leave the index [indexName] on this type's table alone when the schema is compared and migrated: Marten's
         * `IgnoreIndex`. For an index something other than the store made.
         */
        fun ignoreIndex(indexName: String): Builder<T> {
            require(indexName.isNotBlank()) { "The name of an index to ignore must not be blank" }
            ignoredIndexes.add(indexName)
            return this
        }

        /**
         * Lead every computed index of this type with `tenant_id`: Marten's `StartIndexesByTenantId()`, off by
         * default (marten#6144). For a large multi-tenanted table read tenant by tenant. A unique index that is
         * [TenancyScope.GLOBAL] never gets `tenant_id`, so it stays unique across tenants.
         */
        fun startIndexesByTenantId(): Builder<T> { startIndexesByTenantId = true; return this }

        /**
         * The HiLo settings of this type's `int` or `long` id: Marten's `HiloSettings(settings)`. They replace the
         * store's ([StoreOptions.Builder.hiloSequenceDefaults]) and the class's [HiloSequence] as a whole: what
         * [configure] leaves alone is Marten's default, or what an earlier call on this builder set. Refused for a
         * type whose id is not numeric.
         */
        fun hiloSettings(configure: java.util.function.Consumer<HiloSettings.Builder>): Builder<T> {
            val settings = hilo?.toBuilder() ?: HiloSettings.Builder()
            configure.accept(settings)
            return hiloSettings(settings.build())
        }

        /** [hiloSettings] with settings already built. */
        fun hiloSettings(value: HiloSettings): Builder<T> {
            hilo = value
            hiloFromPolicy = false
            return this
        }

        /** The metadata columns of this type and the members they are read into: Marten's `Metadata(m => …)`. */
        fun metadata(configure: java.util.function.Consumer<DocumentMetadataSettings>): Builder<T> {
            configure.accept(DocumentMetadataSettings(this))
            return this
        }

        /**
         * Store [type] in this type's table, with the default alias: Marten's `AddSubClass`. The alias is Marten's,
         * the class's simple name split at its capitals and lower-cased (`CargoTruck` is `cargo_truck`), so a .NET
         * store with the same class names reads the rows.
         */
        fun addSubClass(type: Class<out T>): Builder<T> {
            subClasses.putIfAbsent(checked(type), null)
            return this
        }

        /** Store [type] in this type's table under [alias], which is what `mt_doc_type` holds for it. */
        fun addSubClass(type: Class<out T>, alias: String): Builder<T> {
            require(alias.isNotBlank()) { "A sub-class alias must not be blank" }
            subClasses[checked(type)] = alias.trim().lowercase()
            return this
        }

        /**
         * Store every class the sealed [documentType] permits, and every class those permit, in this type's table:
         * Marten's `AddSubClassHierarchy()`, which finds the sub-classes in the type's assembly. Nothing is scanned
         * here: a type that is not sealed names its sub-classes itself, with [addSubClassHierarchy] or [addSubClass].
         */
        fun addSubClassHierarchy(): Builder<T> {
            if (!documentType.isSealed) throw InvalidDocumentException(
                "${documentType.name} is not sealed, so its sub-classes are not known without scanning the classpath, which the store " +
                    "never does. Name them: addSubClassHierarchy(A.class, B.class), or addSubClass for each")
            addPermitted(documentType)
            return this
        }

        /** Store each of [types] in this type's table, with the default aliases: Marten's `AddSubClassHierarchy(types)`. */
        @SafeVarargs
        fun addSubClassHierarchy(vararg types: Class<out T>): Builder<T> {
            for (type in types) addSubClass(type)
            return this
        }

        private fun addPermitted(sealed: Class<*>) {
            for (permitted in sealed.permittedSubclasses ?: return) {
                subClasses.putIfAbsent(permitted, null)
                if (permitted.isSealed) addPermitted(permitted)
            }
        }

        private fun checked(type: Class<*>): Class<*> {
            if (type == documentType || !documentType.isAssignableFrom(type)) throw InvalidDocumentException(
                "${type.name} is not a sub-class of ${documentType.name}, so it cannot be stored in its table")
            return type
        }

        /**
         * Take every setting [other] made; what it left alone stays as it is here. [declaredUnder] is the tenancy
         * the type had before [other]'s settings, for a foreign key [other] declared before it said anything about
         * tenancy; null leaves such a key undecided.
         */
        internal fun overlay(other: Builder<T>, declaredUnder: TenancyStyle? = null) {
            other.alias?.let { alias = it }
            other.databaseSchemaName?.let { databaseSchemaName = it }
            other.idMember?.let { idMember = it }
            other.useNumericRevisions?.let { useNumericRevisions = it }
            other.useOptimisticConcurrency?.let { useOptimisticConcurrency = it }
            other.versionMember?.let { versionMember = it }
            other.tenancyStyle?.let { tenancyStyle = it }
            other.deleteStyle?.let { deleteStyle = it }
            other.deletedAtIndexed?.let { deletedAtIndexed = it }
            other.hilo?.let { hilo = it; hiloFromPolicy = other.hiloFromPolicy }
            metadataEnabled.putAll(other.metadataEnabled)
            metadataMembers.putAll(other.metadataMembers)
            for ((type, alias) in other.subClasses) if (alias != null || type !in subClasses) subClasses[type] = alias
            for (declaration in other.indexes) {
                indexes.add(if (declaredUnder != null && declaration is IndexDeclaration.DocumentKey && declaration.conjoinedWhenDeclared == null)
                    declaration.declaredUnder(declaredUnder) else declaration)
            }
            ignoredIndexes.addAll(other.ignoredIndexes)
            other.startIndexesByTenantId?.let { startIndexesByTenantId = it }
            other.deletedAtIndex?.let { deletedAtIndex = it }
        }

        /** The annotations on the document class itself: Marten's `applyAnyMartenAttributes`. */
        internal fun applyAnnotations() {
            documentType.getDeclaredAnnotation(DocumentAlias::class.java)?.let { alias(it.value) }
            documentType.getDeclaredAnnotation(DatabaseSchemaName::class.java)?.let { databaseSchemaName(it.value) }
            val multi = documentType.getDeclaredAnnotation(MultiTenanted::class.java) != null
            val single = documentType.getDeclaredAnnotation(SingleTenanted::class.java) != null
            if (multi && single) throw InvalidDocumentException(
                "${documentType.name} is annotated @MultiTenanted and @SingleTenanted: it can only be one of them")
            if (multi) multiTenanted()
            if (single) singleTenanted()
            if (documentType.getDeclaredAnnotation(UseOptimisticConcurrency::class.java) != null) useOptimisticConcurrency(true)
            // Marten's [Version]: the member's type says whether it is a Guid version or a numeric revision
            DocumentMembers.annotated(documentType, Version::class.java)?.let { member -> versionMember(member.name) }
            documentType.getDeclaredAnnotation(SoftDeleted::class.java)?.let { if (it.indexed) softDeletedWithIndex() else softDeleted() }
            // Marten's [HiloSequence]: its own settings object, so what the annotation leaves out is Marten's default
            documentType.getDeclaredAnnotation(HiloSequence::class.java)?.let {
                hiloSettings(HiloSettings.Builder().maxLo(it.maxLo).sequenceName(it.sequenceName).build())
            }
            // Marten's index attributes (#42)
            if (documentType.getDeclaredAnnotation(GinIndexed::class.java) != null) ginIndexJsonData()
            if (documentType.getDeclaredAnnotation(IndexedLastModified::class.java) != null) indexLastModified()
            if (documentType.getDeclaredAnnotation(IndexedCreatedAt::class.java) != null) indexCreatedAt()
            if (documentType.getDeclaredAnnotation(IndexedTenantId::class.java) != null) indexTenantId()
            // Marten's [UniqueIndex]: the members that name one index make it together, in the order declared, and
            // a member that names none is an index by itself. The first member's settings are the index's.
            val unique = LinkedHashMap<String, MutableList<Pair<String, UniqueIndex>>>()
            for ((member, annotation) in DocumentMembers.allAnnotated(documentType, UniqueIndex::class.java)) {
                unique.computeIfAbsent(annotation.indexName.ifEmpty { member }) { ArrayList() }.add(member to annotation)
            }
            for (group in unique.values) {
                val first = group[0].second
                declareUnique(first.indexName, first.tenancyScope, first.indexMethod, group.map { it.first }, first.indexType)
            }
            // Marten's [FullTextIndex]: on the class the whole document; on members, each member adds the index of its
            // group (the members of one index name, or with no name of one configuration) with its own settings, and
            // Marten's check for a full-text index of that name makes the group's declarations one index. Marten
            // reads these before any [DuplicateField], so the index is over the document's text and not a column, and
            // of a member that is also a [DuplicateField] it reads only that attribute: such a member is part of
            // its group's index and adds none by itself.
            documentType.getDeclaredAnnotation(FullTextIndex::class.java)?.let {
                indexes.add(IndexDeclaration.FullText(it.regConfig, null, it.indexName.ifEmpty { null }, null))
            }
            val fullText = DocumentMembers.allAnnotated(documentType, FullTextIndex::class.java)
            val alsoDuplicated = DocumentMembers.allAnnotated(documentType, DuplicateField::class.java).map { it.first }.toSet()
            for ((member, annotation) in fullText) {
                if (member in alsoDuplicated) continue
                val key = annotation.indexName.ifEmpty { annotation.regConfig }
                val group = fullText.filter { (_, other) -> other.indexName.ifEmpty { other.regConfig } == key }.map { it.first }
                indexes.add(IndexDeclaration.FullText(annotation.regConfig, group, annotation.indexName.ifEmpty { null }, null))
            }
            // Marten's [DuplicateField]: the column, and its index with the annotation's method, name and sort order
            for ((member, annotation) in DocumentMembers.allAnnotated(documentType, DuplicateField::class.java)) {
                indexes.add(IndexDeclaration.Duplicate(null, member, annotation.pgType.ifEmpty { null }, annotation.notNull, false) { index ->
                    index.method = annotation.indexMethod
                    if (annotation.indexName.isNotEmpty()) index.named(annotation.indexName)
                    index.sortOrder = annotation.indexSortOrder
                })
            }
            // Marten's [ForeignKey]: the key, and the index on its column
            for ((member, annotation) in DocumentMembers.allAnnotated(documentType, ForeignKey::class.java)) {
                indexes.add(IndexDeclaration.DocumentKey(member, annotation.value.java, null, null, tenancyStyle == TenancyStyle.CONJOINED))
            }
            // Marten's member attributes, and the JVM's own for the columns Marten maps through ITracked
            for ((column, annotation) in MEMBER_ANNOTATIONS) {
                DocumentMembers.annotated(documentType, annotation)?.let { member ->
                    metadataMembers[column] = member.name
                    metadataEnabled[column] = true
                }
            }
        }
    }

    companion object {
        /** Marten's `SchemaConstants.TablePrefix`. */
        const val TABLE_PREFIX: String = "mt_doc_"

        /** Marten's `SchemaConstants.BaseAlias`: what `mt_doc_type` holds for a hierarchy's own type. */
        const val BASE_ALIAS: String = "BASE"

        private val MEMBER_ANNOTATIONS: List<Pair<MetadataColumn, Class<out Annotation>>> = listOf(
            MetadataColumn.LAST_MODIFIED to LastModifiedMetadata::class.java,
            MetadataColumn.CREATED_AT to CreatedAtMetadata::class.java,
            MetadataColumn.TENANT_ID to TenantIdMetadata::class.java,
            MetadataColumn.SOFT_DELETED to SoftDeletedMetadata::class.java,
            MetadataColumn.SOFT_DELETED_AT to SoftDeletedAtMetadata::class.java,
            MetadataColumn.DOCUMENT_TYPE to DocumentTypeMetadata::class.java,
            MetadataColumn.CORRELATION_ID to CorrelationIdMetadata::class.java,
            MetadataColumn.CAUSATION_ID to CausationIdMetadata::class.java,
            MetadataColumn.LAST_MODIFIED_BY to LastModifiedByMetadata::class.java,
            MetadataColumn.HEADERS to HeadersMetadata::class.java,
        )

        private val CAMEL_INNER = Regex("(\\P{Ll})(\\P{Ll}\\p{Ll})")
        private val CAMEL_OUTER = Regex("(\\p{Ll})(\\P{Ll})")

        /**
         * Marten's `GetTypeMartenAlias` for a sub-class: the simple name (with the declaring type's in front for a
         * nested class), split at its capitals as JasperFx's `SplitCamelCase` splits it, joined with underscores and
         * lower-cased. `CargoTruck` is `cargo_truck`.
         */
        @JvmStatic fun defaultSubClassAlias(type: Class<*>): String {
            val simple = type.simpleName
            if (simple.isEmpty()) throw InvalidDocumentException(
                "${type.name} is an anonymous class and cannot be stored in a document hierarchy: it has no name to derive an alias from")
            val declaring = type.declaringClass
            val name = if (declaring == null) simple else declaring.simpleName + "_" + simple
            return CAMEL_OUTER.replace(CAMEL_INNER.replace(name, "$1 $2"), "$1 $2").replace(' ', '_').lowercase()
        }

        private fun subClassesOf(b: Builder<*>): List<SubClassMapping> {
            if (b.subClasses.isEmpty()) return emptyList()
            val result = ArrayList<SubClassMapping>(b.subClasses.size)
            val taken = HashMap<String, Class<*>>()
            for ((type, given) in b.subClasses) {
                val alias = given ?: defaultSubClassAlias(type)
                if (alias.equals(BASE_ALIAS, ignoreCase = true)) throw InvalidDocumentException(
                    "${type.name} cannot be stored under the alias '$alias': that is the alias of the hierarchy's own type, ${b.documentType.name}")
                val other = taken.put(alias, type)
                if (other != null) throw InvalidDocumentException(
                    "${type.name} and ${other.name} would both be stored under the alias '$alias' in the hierarchy of ${b.documentType.name}. " +
                        "Give one of them another: addSubClass(type, alias)")
                result.add(SubClassMapping(type, alias))
            }
            return java.util.List.copyOf(result)
        }

        /**
         * Marten's `defaultDocumentAliasName`: the simple name in lower case, with the declaring type's in front for a
         * nested type. A generic class has one mapping on the JVM (its type arguments are erased), so nothing is added
         * for them.
         */
        @JvmStatic fun defaultAlias(type: Class<*>): String {
            val simple = type.simpleName
            if (simple.isEmpty()) throw InvalidDocumentException(
                "${type.name} is an anonymous class and cannot be a document type: it has no name to derive a table from")
            val declaring = type.declaringClass
            return if (declaring == null) simple.lowercase() else declaring.simpleName.lowercase() + "_" + simple.lowercase()
        }

        /**
         * Marten's `ProjectionVersionAliasPolicy` (#50): the document of a projection of version 2 or later has a
         * table of its own, `mt_doc_<alias>_2`, so that two versions run side by side during a deployment. It is
         * added to whatever alias the application chose, once.
         */
        private fun versioned(alias: String, version: Int): String {
            val suffix = "_$version"
            return if (version <= 1 || alias.endsWith(suffix)) alias else alias + suffix
        }

        /**
         * The mapping of [explicit]'s type: the store's [policies] first, then the type's annotations, then what the
         * application set for it.
         */
        internal fun <T : Any> build(
            explicit: Builder<T>,
            policies: List<DocumentPolicy>,
            storeSchema: String,
            projection: AggregateProjection? = null,
        ): DocumentMapping<T> {
            val settings = Builder(explicit.documentType)
            // Marten puts each policy in front of the ones before it, so the one added first runs last and wins
            for (i in policies.indices.reversed()) policies[i].apply(settings)
            if (projection != null) {
                // Marten's ProjectionDocumentPolicy, the last of its policies: numeric revisions, and for the document
                // of a single-stream projection the stream's version as the revision
                settings.projectionTarget = true
                settings.projectionVersion = projection.version()
                settings.useOptimisticConcurrency = false
                settings.useNumericRevisions = true
                settings.versionFromMatchingStream = projection.scope() == AggregationScope.SINGLE_STREAM
            }
            settings.hiloFromPolicy = settings.hilo != null
            settings.applyAnnotations()
            settings.overlay(explicit, settings.tenancyStyle ?: TenancyStyle.SINGLE)
            return DocumentMapping(settings, Builder(explicit.documentType).also { it.overlay(explicit) }, storeSchema)
        }
    }
}

/** A document type the store cannot map: Marten's `InvalidDocumentException`. */
class InvalidDocumentException(message: String) : RuntimeException(message)

/**
 * A document was stored with an empty id that the store may not assign: the id member is read-only, or its type is
 * one the store never generates (a `String`, a day). The message names the ways out: for a read-only `int` or `long`
 * id, the session call that draws one before the document is constructed. Raised by the call that stores the
 * document, never by `saveChanges()`.
 */
class DocumentIdRequiredException(message: String) : IllegalArgumentException(message)

/**
 * An `update` of a document that is not stored: Marten's `NonExistentDocumentException`. Raised by `saveChanges()`,
 * which then commits nothing.
 */
class NonExistentDocumentException(val documentType: Class<*>, val id: Any) :
    net.jasperfx.weasel.DomainException("Nonexistent document ${documentType.name}: $id")

/**
 * A document was asked for, deleted or checked by an id of another type than its id member's: Marten's
 * `DocumentIdTypeMismatchException`. A strong-typed id is given as its own type, never as the value it wraps.
 */
class DocumentIdTypeMismatchException(val documentType: Class<*>, val idType: Class<*>, val givenType: Class<*>) :
    IllegalArgumentException("The id of a ${documentType.name} is a ${idType.name}, not a ${givenType.name}")
