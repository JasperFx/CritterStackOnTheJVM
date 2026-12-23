package net.jasperfx.marten

import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.storage.DocumentIdentity
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier

/**
 * How one document type is stored: Marten's `DocumentMapping`, cut down to what the first step of document storage
 * needs (#34). Immutable. A type gets one of these when the application registers it
 * ([StoreOptions.Builder.registerDocumentType], [StoreOptions.Builder.document]) or, with every setting at its
 * default, the first time a session uses the type. Nothing is found by scanning the classpath.
 *
 * The database names are Marten's, so a .NET store can share the table: `mt_doc_<alias>` in the store's schema, the
 * alias being the type's simple name in lower case (a nested type's is `<outer>_<inner>`).
 *
 * Binary compatibility (#10): a new setting is a new [Builder] member and a new property here.
 */
class DocumentMapping<T : Any> private constructor(b: Builder<T>, storeSchema: String) {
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
    val useNumericRevisions: Boolean = b.useNumericRevisions

    /**
     * Single, or conjoined: a `tenant_id` column that leads the primary key, so the same id is a different document
     * in each tenant. Marten's `MultiTenanted()`.
     */
    val tenancyStyle: TenancyStyle = b.tenancyStyle

    internal val identity: DocumentIdentity<T> = DocumentIdentity.resolve(b.documentType, b.idMember)

    /** The name of the member holding the document's id. */
    val idMember: String get() = identity.memberName

    /** The id member's declared type: `UUID`, `String`, or a type wrapping one of them. */
    val idType: Class<*> get() = identity.declaredType

    internal fun toBuilder(): Builder<T> {
        val builder = Builder(documentType).useNumericRevisions(useNumericRevisions).tenancyStyle(tenancyStyle)
        builder.alias = explicitAlias
        builder.databaseSchemaName = explicitSchema
        builder.idMember = explicitIdMember
        return builder
    }

    private val explicitAlias: String? = b.alias
    private val explicitSchema: String? = b.databaseSchemaName
    private val explicitIdMember: String? = b.idMember

    override fun toString(): String =
        "DocumentMapping(${documentType.name}, table=${tableName.qualifiedName}, id=$idMember: ${idType.simpleName}, " +
            "useNumericRevisions=$useNumericRevisions, tenancyStyle=$tenancyStyle)"

    /** Every setting starts at Marten's default. */
    class Builder<T : Any> internal constructor(internal val documentType: Class<T>) {
        internal var alias: String? = null
        internal var databaseSchemaName: String? = null
        internal var idMember: String? = null
        internal var useNumericRevisions: Boolean = false
        internal var tenancyStyle: TenancyStyle = TenancyStyle.SINGLE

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

        fun useNumericRevisions(value: Boolean): Builder<T> { useNumericRevisions = value; return this }

        fun tenancyStyle(value: TenancyStyle): Builder<T> { tenancyStyle = value; return this }

        /** Conjoined tenancy: Marten's `MultiTenanted()`. */
        fun multiTenanted(): Builder<T> = tenancyStyle(TenancyStyle.CONJOINED)

        internal fun build(storeSchema: String): DocumentMapping<T> = DocumentMapping(this, storeSchema)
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

        internal fun <T : Any> defaultFor(type: Class<T>, storeSchema: String): DocumentMapping<T> = Builder(type).build(storeSchema)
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
