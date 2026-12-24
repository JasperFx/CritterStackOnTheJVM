package net.jasperfx.marten

import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.storage.DocumentIdentity
import net.jasperfx.marten.storage.DocumentMember
import net.jasperfx.marten.storage.DocumentMembers
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import java.util.UUID

/**
 * How one document type is stored: Marten's `DocumentMapping`, cut down to what the first step of document storage
 * needs (#34). Immutable. A type gets one of these when the application registers it
 * ([StoreOptions.Builder.registerDocumentType], [StoreOptions.Builder.document]) or the first time a session uses
 * the type. Nothing is found by scanning the classpath.
 *
 * A mapping's settings come from three places, each winning over the one before (#36), which is Marten's order:
 * the store's policies ([DocumentPolicy], [StoreOptions.Builder.forAllDocuments]), the one added last first, so of
 * two policies that set the same value the one added first wins; the annotations on the document class
 * ([DocumentAlias], [DatabaseSchemaName], [MultiTenanted], [SingleTenanted], [UseOptimisticConcurrency]) and on its
 * members ([Version]); and what the application set for the type with [StoreOptions.Builder.document].
 *
 * The database names are Marten's, so a .NET store can share the table: `mt_doc_<alias>` in the store's schema, the
 * alias being the type's simple name in lower case (a nested type's is `<outer>_<inner>`).
 *
 * Binary compatibility (#10): a new setting is a new [Builder] member and a new property here.
 */
class DocumentMapping<T : Any> private constructor(b: Builder<T>, private val explicit: Builder<T>, storeSchema: String) {
    val documentType: Class<T> = b.documentType

    /** The name the table is derived from: Marten's `Alias`. Lower case. */
    val alias: String = b.alias ?: defaultAlias(b.documentType)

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

    init {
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
        version = member
        revisionIsInt = int
    }

    /**
     * Single, or conjoined: a `tenant_id` column that leads the primary key, so the same id is a different document
     * in each tenant. Marten's `MultiTenanted()`.
     */
    val tenancyStyle: TenancyStyle = b.tenancyStyle ?: TenancyStyle.SINGLE

    internal val identity: DocumentIdentity<T> = DocumentIdentity.resolve(b.documentType, b.idMember)

    /** The name of the member holding the document's id. */
    val idMember: String get() = identity.memberName

    /** The id member's declared type: `UUID`, `String`, `LocalDate`, or a type wrapping one of them. */
    val idType: Class<*> get() = identity.declaredType

    /** What the application set for this type, without what policies and annotations added: they are applied again. */
    internal fun toBuilder(): Builder<T> = Builder(documentType).also { it.overlay(explicit) }

    override fun toString(): String =
        "DocumentMapping(${documentType.name}, table=${tableName.qualifiedName}, id=$idMember: ${idType.simpleName}, " +
            "useNumericRevisions=$useNumericRevisions, useOptimisticConcurrency=$useOptimisticConcurrency, " +
            "versionMember=$versionMember, tenancyStyle=$tenancyStyle)"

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
        internal var tenancyStyle: TenancyStyle? = null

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

        /** Take every setting [other] made; what it left alone stays as it is here. */
        internal fun overlay(other: Builder<T>) {
            other.alias?.let { alias = it }
            other.databaseSchemaName?.let { databaseSchemaName = it }
            other.idMember?.let { idMember = it }
            other.useNumericRevisions?.let { useNumericRevisions = it }
            other.useOptimisticConcurrency?.let { useOptimisticConcurrency = it }
            other.versionMember?.let { versionMember = it }
            other.tenancyStyle?.let { tenancyStyle = it }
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
        }
    }

    companion object {
        /** Marten's `SchemaConstants.TablePrefix`. */
        const val TABLE_PREFIX: String = "mt_doc_"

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
         * The mapping of [explicit]'s type: the store's [policies] first, then the type's annotations, then what the
         * application set for it.
         */
        internal fun <T : Any> build(explicit: Builder<T>, policies: List<DocumentPolicy>, storeSchema: String): DocumentMapping<T> {
            val settings = Builder(explicit.documentType)
            // Marten puts each policy in front of the ones before it, so the one added first runs last and wins
            for (i in policies.indices.reversed()) policies[i].apply(settings)
            settings.applyAnnotations()
            settings.overlay(explicit)
            return DocumentMapping(settings, Builder(explicit.documentType).also { it.overlay(explicit) }, storeSchema)
        }
    }
}

/** A document type the store cannot map: Marten's `InvalidDocumentException`. */
class InvalidDocumentException(message: String) : RuntimeException(message)

/**
 * A document was stored with an empty id that the store may not assign: the id member is read-only, or its type is
 * one the store never generates (a `String`). The message names the ways out. Raised by the call that stores the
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
