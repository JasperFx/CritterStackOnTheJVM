package net.jasperfx.marten

import java.time.Instant
import java.util.UUID

/** What `delete` does to a document's row: Marten's `DeleteStyle`. */
enum class DeleteStyle {
    /** The row is deleted. The default. */
    REMOVE,

    /** The row stays, marked `mt_deleted` with the time in `mt_deleted_at`: a soft delete. */
    SOFT_DELETE,
}

/**
 * The metadata columns of a document table (#37): Marten's `DocumentMetadataCollection`, with Marten 10's names and
 * defaults. A column is in the table when it is enabled, and a column mapped to a member ([DocumentMapping.Builder.metadata],
 * or one of the member annotations) is enabled by that.
 *
 * The numeric revision has no entry: it is [VERSION]'s column, `mt_version`, as a number.
 */
enum class MetadataColumn(
    /** The column's name, which is Marten's. */
    val columnName: String,
    internal val onByDefault: Boolean,
    internal val kind: MetadataKind,
) {
    /** `mt_version`: the Guid version, a new one at every write. On unless switched off, and always on for a guarded type. */
    VERSION("mt_version", true, MetadataKind.VERSION),

    /** `mt_last_modified`: the server's time of the last write. On by default. */
    LAST_MODIFIED("mt_last_modified", true, MetadataKind.TIMESTAMP),

    /** `mt_dotnet_type`: the class of the stored document; a JVM class name here. On by default. Never read into a member. */
    DOTNET_TYPE("mt_dotnet_type", true, MetadataKind.NONE),

    /** `mt_created_at`: the server's time of the insert, never written afterwards. Off by default in Marten 10. */
    CREATED_AT("mt_created_at", false, MetadataKind.TIMESTAMP),

    /** `correlation_id`: the session's correlation id at the write. Off by default in Marten 10. */
    CORRELATION_ID("correlation_id", false, MetadataKind.STRING),

    /** `causation_id`: the session's causation id at the write. Off by default in Marten 10. */
    CAUSATION_ID("causation_id", false, MetadataKind.STRING),

    /** `last_modified_by`: the session's user name at the write. Off by default in Marten 10. */
    LAST_MODIFIED_BY("last_modified_by", false, MetadataKind.STRING),

    /** `headers`: the session's headers at the write, as JSON. Off by default in Marten 10. */
    HEADERS("headers", false, MetadataKind.HEADERS),

    /** `tenant_id`: there with conjoined tenancy and not otherwise. */
    TENANT_ID("tenant_id", false, MetadataKind.STRING),

    /** `mt_doc_type`: the alias of the stored class, in a document hierarchy and not otherwise. */
    DOCUMENT_TYPE("mt_doc_type", false, MetadataKind.STRING),

    /** `mt_deleted`: true for a soft-deleted document. There for a soft-deleted type and not otherwise. */
    SOFT_DELETED("mt_deleted", false, MetadataKind.BOOLEAN),

    /** `mt_deleted_at`: when the document was soft-deleted, or null. */
    SOFT_DELETED_AT("mt_deleted_at", false, MetadataKind.TIMESTAMP),
}

/** What a member mapped to a metadata column may hold. */
internal enum class MetadataKind {
    /** The version member: a `UUID`, an `int` or a `long`, checked with the concurrency settings. */
    VERSION,

    /** An `Instant` or an `OffsetDateTime`. */
    TIMESTAMP,

    /** A `String`. */
    STRING,

    /** A `boolean`. */
    BOOLEAN,

    /** A `Map`. */
    HEADERS,

    /** No member. */
    NONE,
}

/**
 * The metadata settings of one document type: Marten's `Metadata(m => …)`. Reached through
 * [DocumentMapping.Builder.metadata].
 *
 * ```java
 * .document(Note.class, mapping -> mapping.metadata(m -> {
 *     m.createdAt().enabled(true);
 *     m.correlationId().mapTo("correlationId");   // a member by name; mapping one enables the column
 * }))
 * ```
 */
class DocumentMetadataSettings internal constructor(private val owner: DocumentMapping.Builder<*>) {
    /** One column's settings: Marten's `Column<T>`. */
    inner class Column internal constructor(val column: MetadataColumn) {
        /** Put the column in the table, or leave it out. */
        fun enabled(value: Boolean): Column {
            owner.metadataEnabled[column] = value
            return this
        }

        /**
         * The member a load reads the column into, by name: a field, a record component, or a getter's property name.
         * Marten's `MapTo`. It enables the column.
         */
        fun mapTo(memberName: String): Column {
            require(memberName.isNotBlank()) { "The member's name must not be blank" }
            if (column == MetadataColumn.VERSION) {
                owner.versionMember(memberName)
            } else {
                require(column.kind != MetadataKind.NONE) { "${column.columnName} is never read into a member" }
                owner.metadataMembers[column] = memberName
                owner.metadataEnabled[column] = true
            }
            return this
        }
    }

    fun column(column: MetadataColumn): Column = Column(column)

    fun version(): Column = Column(MetadataColumn.VERSION)
    fun lastModified(): Column = Column(MetadataColumn.LAST_MODIFIED)
    fun dotNetType(): Column = Column(MetadataColumn.DOTNET_TYPE)
    fun createdAt(): Column = Column(MetadataColumn.CREATED_AT)
    fun correlationId(): Column = Column(MetadataColumn.CORRELATION_ID)
    fun causationId(): Column = Column(MetadataColumn.CAUSATION_ID)
    fun lastModifiedBy(): Column = Column(MetadataColumn.LAST_MODIFIED_BY)
    fun headers(): Column = Column(MetadataColumn.HEADERS)
    fun tenantId(): Column = Column(MetadataColumn.TENANT_ID)
    fun documentType(): Column = Column(MetadataColumn.DOCUMENT_TYPE)
    fun softDeleted(): Column = Column(MetadataColumn.SOFT_DELETED)
    fun softDeletedAt(): Column = Column(MetadataColumn.SOFT_DELETED_AT)

    /**
     * Leave `mt_last_modified`, `mt_dotnet_type` and the Guid `mt_version` out of the table, for leaner storage:
     * Marten's `DisableInformationalFields`. A type guarded by its version keeps `mt_version`.
     */
    fun disableInformationalFields(): DocumentMetadataSettings {
        owner.metadataEnabled[MetadataColumn.LAST_MODIFIED] = false
        owner.metadataEnabled[MetadataColumn.DOTNET_TYPE] = false
        owner.metadataEnabled[MetadataColumn.VERSION] = false
        return this
    }
}

/** A class stored in the table of another: Marten's `SubClassMapping`. */
class SubClassMapping internal constructor(
    /** The class. */
    val documentType: Class<*>,
    /** What `mt_doc_type` holds for a document of this class. */
    val alias: String,
)

/**
 * What the store holds about one document beside the document itself: Marten's `DocumentMetadata`, the answer of
 * `session.metadataFor(document)`. A value the table has no column for is null (false for [deleted], 0 for
 * [currentRevision], empty for [headers]).
 */
class DocumentMetadata internal constructor(
    /** The document's id, as the session takes one. */
    val id: Any,
    /** The Guid version, for a type without numeric revisions. */
    val currentVersion: UUID?,
    /** The numeric revision, for a type with numeric revisions; else 0. */
    val currentRevision: Long,
    val lastModified: Instant?,
    val createdAt: Instant?,
    /** The class the document was stored as: `mt_dotnet_type`. */
    val dotNetType: String?,
    /** The alias of the stored class in its hierarchy: `mt_doc_type`. */
    val documentType: String?,
    val deleted: Boolean,
    val deletedAt: Instant?,
    val tenantId: String?,
    val correlationId: String?,
    val causationId: String?,
    val lastModifiedBy: String?,
    val headers: Map<String, Any?>,
) {
    override fun toString(): String =
        "DocumentMetadata(id=$id, currentVersion=$currentVersion, currentRevision=$currentRevision, lastModified=$lastModified, " +
            "deleted=$deleted, tenantId=$tenantId)"
}
