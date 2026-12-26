package net.jasperfx.marten.storage

import net.jasperfx.events.SequentialGuid
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DeleteStyle
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.DocumentMetadata
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.MetadataColumn
import net.jasperfx.marten.NonExistentDocumentException
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.ConcurrencyException
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.ScalarReader
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.SqlStates
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.migrations.FeatureSchemaBase
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaObject
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The schema objects of one document type: Marten's `DocumentSchema`. One table and nothing else: Marten 10 has no
 * per-document functions (marten#4404 removed `mt_upsert_`, `mt_insert_`, `mt_update_` and `mt_overwrite_`), and a
 * schema Marten 10 created holds none. Keyed by the document type, as Marten keys it.
 */
internal class DocumentFeature(
    val mapping: DocumentMapping<*>,
    migrator: Migrator,
    members: StoredMembers,
    references: DocumentReferences,
) : FeatureSchemaBase(mapping.alias, migrator) {
    /** The table with its indexes and foreign keys (#42). Building it checks every member one is declared over. */
    val table = DocumentTables.tableFor(mapping, members, references)

    /**
     * The document types this type's foreign keys point at, each once, without the type itself: Marten's
     * `DocumentMapping.ReferencedTypes`. Their tables are created first and their documents written first.
     */
    val referencedTypes: List<Class<*>> = table.foreignKeys.filterIsInstance<net.jasperfx.marten.DocumentForeignKey>()
        .map { it.referenceDocumentType }.filter { it != mapping.documentType }.distinct()

    override val storageType: Class<*> get() = mapping.documentType

    override fun schemaObjects(): Iterable<SchemaObject> = listOf(table)

    /** Marten's `DocumentSchema.DependentTypes`: the `mt_immutable_*` helpers come first, then the referenced types. */
    override fun dependentTypes(): List<Class<*>> =
        if (referencedTypes.isEmpty()) SYSTEM_FUNCTIONS else SYSTEM_FUNCTIONS + referencedTypes

    private companion object {
        val SYSTEM_FUNCTIONS: List<Class<*>> = java.util.List.of(SystemFunctionsFeature::class.java)
    }
}

/** The columns a load selects for the member mapped to them, after the document type and the version, in Marten's order. */
/** Reads the server's text output of a `timestamptz`, as a field of a `row(…)` value carries it (#41). */
private val TIMESTAMPS: ScalarReader<OffsetDateTime> = ScalarReader.of(OffsetDateTime::class.java)!!

private val SELECTED_WITH_A_MEMBER = listOf(
    MetadataColumn.TENANT_ID, MetadataColumn.LAST_MODIFIED, MetadataColumn.CREATED_AT, MetadataColumn.CORRELATION_ID,
    MetadataColumn.CAUSATION_ID, MetadataColumn.LAST_MODIFIED_BY, MetadataColumn.SOFT_DELETED, MetadataColumn.SOFT_DELETED_AT,
)

/** A write's outcome before its commit: nothing to put onto the document or the session. */
private const val NOTHING = -1L

/** A write's outcome before its commit: its Guid version went in. A numeric revision is its own positive value. */
private const val GUID_VERSION = 0L

/** How a document type's writes are guarded: Marten's `ConcurrencyMode`. */
internal enum class ConcurrencyMode {
    /** A Guid version that every write replaces; nothing is checked. */
    OFF,

    /** A Guid version that a write must find unchanged. */
    OPTIMISTIC,

    /** A numeric revision: 0 writes the next one, anything else goes only over a lower stored one. */
    NUMERIC,
}

/**
 * [DocumentStorage] for a mapped type (#34): Marten's closed-shape document storage, for the lightweight and
 * identity-map styles, with load by id and the writes. It holds the statements of its table, written once from the
 * mapping, and the store's serializer.
 *
 * The statements are Marten 10's own (`DocumentStorageDescriptorBuilder`), not function calls. By [ConcurrencyMode]:
 * - **Off** (the default): `insert … on conflict (<key>) do update set data, mt_version, mt_dotnet_type,
 *   mt_last_modified`. Every write puts a new Guid version; nothing is checked.
 * - **Optimistic** (#37): the same, ending `where d.mt_version = ?`: the version the session expects, which is the one
 *   the document's version member holds when it is set, else the one the session loaded or last wrote. A document
 *   that is not stored yet is inserted whatever is expected. A write the guard refuses changes no row and fails the
 *   save with a [ConcurrencyException]. The update carries the same guard.
 * - **Numeric revisions**: a revision of 0 means "the next one" (1 for a new row, the stored one plus one otherwise).
 *   A given revision is written as it is, and only over a lower stored one: `where ? = 0 or mt_version < ?`. A write
 *   the guard refuses changes no row, and fails the save with a [ConcurrencyException].
 * - **Overwrite**: the upsert without its guard, for a session opened with its concurrency checks off. Only `store`
 *   has one: the update keeps its guard in every session, as Marten's `Update` does (#38).
 * - **Conjoined tenancy**: `tenant_id` is the first column and the first part of the conflict target.
 *
 * The insert and the update (#36) are Marten 10's too (`BuildInsertSql`, `BuildUpdateSql`), with the same columns:
 * - **Insert**: `insert … on conflict (<key>) do nothing`. A row that was not inserted fails the save with a
 *   [DocumentAlreadyExistsException], and the stored document is untouched.
 * - **Update**: `update … set … where id = ?`. A row that was not there fails the save with a
 *   [NonExistentDocumentException]. On numeric revisions it writes the next revision.
 * - **Delete**: `delete … where id = ?`, Marten's hard delete. An id that is not stored is not an error.
 *
 * **The version member** (#37). A load reads `mt_version` beside the document when the type is optimistically
 * concurrent or has a version member, and gives the member the stored value: through its setter, or, for a member
 * the store cannot set, by putting the value into the JSON before the document is built, so it arrives through the
 * constructor. A write that went through puts the new version onto a settable member. For a numeric revision that
 * takes `returning mt_version`, and only then: every other statement returns no rows, and the affected-row count
 * says what happened.
 *
 * `mt_last_modified` is the server's `transaction_timestamp()`, as in Marten. `mt_dotnet_type` holds the JVM class
 * name of the document that was stored, which in a hierarchy is the sub-class's.
 *
 * **Metadata** (#37, Marten's `DocumentStorageDescriptorBuilder`). Every write puts the session's correlation id,
 * causation id, user name and headers into the columns the mapping has, and, before the document is serialized, onto
 * the settable members mapped to them, so the session wins over what the document carried. `mt_created_at` is never
 * written: its default fills it at the insert. A load selects, beside `data`, each column that has a member
 * (`headers` excepted: its member has what the JSON holds, as in Marten) and gives the member the column's value,
 * the way the version member gets its own.
 *
 * **Soft delete** (#37). On a soft-deleted type `delete` is `update … set mt_deleted = True, mt_deleted_at = now()
 * where … and d.mt_deleted = False`, so deleting twice keeps the first time, and [hardDelete] is the `delete`. Every
 * write puts `mt_deleted = false` and `mt_deleted_at = null`: storing a soft-deleted document again brings it back.
 * A load by id does not look at `mt_deleted`, as in Marten: it returns a soft-deleted document, with its members
 * saying so.
 *
 * **Hierarchies** (#37). The table of a hierarchy has `mt_doc_type`, which a write fills with the alias of the
 * document's class (`BASE` for the mapping's own type) and a load reads to choose the class the JSON is turned
 * into. The JSON holds no discriminator. [SubClassDocumentStorage] is the storage of a sub-class: this one, with a
 * load that answers only for its own class.
 */
internal class MappedDocumentStorage<T : Any>(
    val mapping: DocumentMapping<T>,
    private val serializer: StoreSerializer,
    /** The HiLo sequence of a numeric id (#38); null for any other id. */
    private val sequence: HiloIdSequence? = null,
    /** The store's own schema, where its system functions are: `mt_jsonb_patch` is called there, whatever schema the table is in. */
    storeSchema: String = mapping.tableName.schema.value,
    /** How SQL reads the members of the store's documents (#42); null for a storage built apart from a store, which makes its own. */
    members: StoredMembers? = null,
    /** The store's `mt_streams` (#8): where a snapshot's write reads the version of its stream. Needed only by such a mapping. */
    private val streamsTable: DbObjectName? = null,
) : DocumentStorage<T> {
    /** The duplicated fields (#42), in the order of their columns: every write fills them from the document. */
    private val duplicated: List<DuplicatedField> =
        if (mapping.indexDeclarations.isEmpty()) emptyList() else DuplicatedFields.resolve(mapping, members ?: StoredMembers(serializer, storeSchema))
    private val identity = mapping.identity
    override val conjoined = mapping.tenancyStyle == TenancyStyle.CONJOINED
    private val mode: ConcurrencyMode = when {
        mapping.useNumericRevisions -> ConcurrencyMode.NUMERIC
        mapping.useOptimisticConcurrency -> ConcurrencyMode.OPTIMISTIC
        else -> ConcurrencyMode.OFF
    }
    private val numeric = mode == ConcurrencyMode.NUMERIC
    private val optimistic = mode == ConcurrencyMode.OPTIMISTIC
    private val typeName: String = mapping.documentType.name
    private val hierarchy = mapping.isHierarchy
    private val softDeletes = mapping.deleteStyle == DeleteStyle.SOFT_DELETE

    /** False only for an unguarded type whose informational fields are switched off: the table has no `mt_version`. */
    private val hasVersionColumn = mapping.hasMetadata(MetadataColumn.VERSION)
    private val writesDotNetType = mapping.hasMetadata(MetadataColumn.DOTNET_TYPE)
    private val writesLastModified = mapping.hasMetadata(MetadataColumn.LAST_MODIFIED)
    private val writesCorrelationId = mapping.hasMetadata(MetadataColumn.CORRELATION_ID)
    private val writesCausationId = mapping.hasMetadata(MetadataColumn.CAUSATION_ID)
    private val writesLastModifiedBy = mapping.hasMetadata(MetadataColumn.LAST_MODIFIED_BY)
    private val writesHeaders = mapping.hasMetadata(MetadataColumn.HEADERS)

    private val versionMember: DocumentMember? = mapping.version

    /**
     * The member a load and a write that went through give `mt_version`: the version member, or, for a snapshot
     * that maps none, the member JasperFx's rule finds (marten#6230). Only [versionMember] is ever read for a write.
     */
    private val versionTarget: DocumentMember? = mapping.member(MetadataColumn.VERSION)
    private val versionTargetIsInt = versionTarget != null && DocumentMembers.box(versionTarget.type) == Int::class.javaObjectType

    /** True when a write with no revision of its own takes the version of the stream of the document's id (#8). */
    private val streamVersioned = mapping.versionFromMatchingStream

    init {
        require(!streamVersioned || streamsTable != null) { "$typeName takes its revision from its stream, and its storage was given no stream table" }
    }

    // the members a write stamps with the session's values before the document is serialized: Marten's ApplyToDocument
    private val correlationIdSetter = mapping.member(MetadataColumn.CORRELATION_ID)?.write
    private val causationIdSetter = mapping.member(MetadataColumn.CAUSATION_ID)?.write
    private val lastModifiedBySetter = mapping.member(MetadataColumn.LAST_MODIFIED_BY)?.write
    private val headersSetter = mapping.member(MetadataColumn.HEADERS)?.write
    private val stamps = correlationIdSetter != null || causationIdSetter != null || lastModifiedBySetter != null || headersSetter != null

    private val deletedMember: DocumentMember? = mapping.member(MetadataColumn.SOFT_DELETED)
    private val deletedAtMember: DocumentMember? = mapping.member(MetadataColumn.SOFT_DELETED_AT)

    /** True when a load reads `mt_version` beside the document. */
    private val selectsVersion = optimistic || versionTarget != null

    /** True when a numeric write returns the revision it stored, to put it onto the document. */
    private val returnsRevision = numeric && versionTarget?.isSettable == true

    /**
     * One column a load reads beside `data`, and the member that gets its value, if any. The columns come in Marten's
     * select order: the document type, the version, then the rest.
     */
    private class Extra(
        val column: MetadataColumn,
        /** The member that gets the value, or null: the type column and the version of a type with no member are read for the storage's own use. */
        val member: DocumentMember?,
        /** The JSON name of a member the store cannot set: the value goes into the JSON before the document is built. */
        val jsonName: String?,
        /** True when a null column sets the member to null (the deleted-at time); else a null leaves the member alone, as in Marten. */
        val keepsNull: Boolean,
    )

    private val extras: Array<Extra> = buildExtras()
    private val versionSlot: Int = extras.indexOfFirst { it.column == MetadataColumn.VERSION }
    private val overlays: Int = extras.count { it.jsonName != null }

    private fun buildExtras(): Array<Extra> {
        val jsonNames: Map<String, String> by lazy(LazyThreadSafetyMode.NONE) { serializer.jsonNames(mapping.documentType) }
        fun extra(column: MetadataColumn, always: Boolean): Extra? {
            val member = mapping.member(column)
            if (member == null) return if (always) Extra(column, null, null, false) else null
            val jsonName = if (member.isSettable) null else jsonNames[member.name] ?: throw InvalidDocumentException(
                "$typeName.${member.name} holds ${column.columnName}, and the store can neither set it (it is read-only) nor supply it " +
                    "through the constructor (it is not part of the stored JSON). Make it settable, or let it be serialized")
            return Extra(column, member, jsonName, column == MetadataColumn.SOFT_DELETED_AT)
        }
        val list = ArrayList<Extra>()
        extra(MetadataColumn.DOCUMENT_TYPE, hierarchy)?.let(list::add)
        extra(MetadataColumn.VERSION, optimistic)?.let(list::add)
        for (column in SELECTED_WITH_A_MEMBER) extra(column, false)?.let(list::add)
        return list.toTypedArray()
    }

    private val loadSql: String = select(many = false)
    private val loadManySql: String = select(many = true)
    private val upsertSql: String = buildUpsert(guarded = true)
    private val overwriteSql: String = if (mode == ConcurrencyMode.OFF) upsertSql else buildUpsert(guarded = false)
    private val insertSql: String = buildInsert()
    private val updateSql: String = buildUpdate()
    private val hardDeleteSql: String = byId(SqlText().append("delete from ")).toString()
    private val deleteSql: String = if (softDeletes) buildSoftDelete() else hardDeleteSql
    private val unDeleteSql: String? = if (softDeletes) buildUnDelete() else null
    private val metadataSql: String = buildMetadataSelect()
    private val existsSql: String = byId(SqlText().append("select exists(select 1 from ")).append(")").toString()
    private val patchFunction = DbObjectName(Identifier.of(storeSchema), Identifier.of("mt_jsonb_patch"))
    private val patchSql: String = buildPatch(0)

    /** The patch statement of each sub-class, which adds the classes a row may hold. Written once; never changed. */
    private val subClassPatches: Map<Class<*>, SubClassPatch> = buildSubClassPatches()

    private class SubClassPatch(val sql: String, val aliases: Array<String>)

    /** The `COPY` statements of this table and its row (#40). */
    private val bulkLoader = DocumentBulkLoader(mapping, serializer, ::emptySessionMembers, duplicated)

    override val documentType: Class<T> get() = mapping.documentType
    override val featureType: Class<*> get() = mapping.documentType
    override val readsEventTables: Boolean get() = mapping.versionFromMatchingStream

    override fun bulkLoader(): DocumentBulkLoader<*> = bulkLoader

    override fun identity(document: T): Any = identity.idOf(document)

    override fun assignIdentity(document: T): Any = identity.assignIfEmpty(document, SequentialGuid::nextPostgresOrder, ::nextNumber)

    private fun nextNumber(): Long = (sequence ?: throw IllegalStateException(
        "${documentType.name} has a numeric id and its storage was given no HiLo sequence")).nextLong()

    override fun nextNumericId(asInt: Boolean): Long {
        when (identity.columnType) {
            IdColumnType.INT -> return identity.intId(nextNumber()).toLong()
            IdColumnType.LONG -> {
                if (asInt) throw IllegalArgumentException(
                    "The id of a ${documentType.name} is a long: draw it with nextId, which answers a long")
                return nextNumber()
            }
            else -> throw IllegalArgumentException(
                "The id of a ${documentType.name} is a ${identity.declaredType.simpleName}, which is not drawn from a sequence: " +
                    "only an int or a long id is")
        }
    }

    override fun resetHiloSequenceFloor(floor: Long) {
        (sequence ?: throw IllegalArgumentException(
            "The id of a ${documentType.name} is a ${identity.declaredType.simpleName}, which is not drawn from a sequence: " +
                "only an int or a long id has a HiLo sequence to move")).setFloor(floor)
    }

    override fun requireIdentity(document: T): Any = identity.required(document)

    override fun identityKey(id: Any): Any = identity.keyOf(id)

    override fun streamIdentityKey(streamId: Any): Any = identity.ofStream(streamId) ?: identity.keyOf(streamId)

    override fun setIdentity(document: T, id: Any) = identity.assign(document, id)

    override fun applyStreamVersion(document: T, version: Long) {
        val write = versionTarget?.write ?: return
        if (numeric) write(document, if (versionTargetIsInt) version.toInt() else version)
    }

    /** `select d.data, <the columns read beside it> from <table> as d`: every load starts with it. */
    private fun selectFrom(): SqlText {
        val sql = SqlText().append("select d.data")
        for (extra in extras) {
            when (extra.column) {
                MetadataColumn.DOCUMENT_TYPE -> sql.append(", d.mt_doc_type")
                MetadataColumn.VERSION -> sql.append(", d.mt_version")
                MetadataColumn.TENANT_ID -> sql.append(", d.tenant_id")
                MetadataColumn.LAST_MODIFIED -> sql.append(", d.mt_last_modified")
                MetadataColumn.CREATED_AT -> sql.append(", d.mt_created_at")
                MetadataColumn.CORRELATION_ID -> sql.append(", d.correlation_id")
                MetadataColumn.CAUSATION_ID -> sql.append(", d.causation_id")
                MetadataColumn.LAST_MODIFIED_BY -> sql.append(", d.last_modified_by")
                MetadataColumn.SOFT_DELETED -> sql.append(", d.mt_deleted")
                MetadataColumn.SOFT_DELETED_AT -> sql.append(", d.mt_deleted_at")
                MetadataColumn.DOTNET_TYPE, MetadataColumn.HEADERS -> {} // never selected with the document
            }
        }
        return sql.append(" from ").appendIdentifier(mapping.tableName).append(" as d")
    }

    private fun select(many: Boolean): String {
        val sql = selectFrom().append(" where ")
        if (!many) {
            sql.append("d.id = ?")
        } else {
            when (identity.columnType) {
                IdColumnType.UUID -> sql.append("d.id = any(?::uuid[])")
                IdColumnType.STRING -> sql.append("d.id = any(?::varchar[])")
                IdColumnType.DATE -> sql.append("d.id = any(?::date[])")
                IdColumnType.INT -> sql.append("d.id = any(?::integer[])")
                IdColumnType.LONG -> sql.append("d.id = any(?::bigint[])")
            }
        }
        if (conjoined) sql.append(" and d.tenant_id = ?")
        return sql.toString()
    }

    /** Marten's `BuildUpsertSql`, and its `BuildOverwriteSql` when not [guarded]. */
    private fun buildUpsert(guarded: Boolean): String {
        val sql = SqlText().append("insert into ").appendIdentifier(mapping.tableName).append(" as d (")
        if (conjoined) sql.append("tenant_id, ")
        sql.append("id, data")
        writtenColumns(sql)
        if (hasVersionColumn) sql.append(", \"mt_version\"")
        sql.append(") values (")
        if (conjoined) sql.append("?, ")
        sql.append("?, ?::jsonb")
        writtenValues(sql)
        if (streamVersioned) {
            // the row's id cannot be read inside VALUES, so the stream is found by the id bound again
            streamVersion(sql.append(", CASE WHEN ? = 0 THEN "), "?", "1").append(" ELSE ? END")
        } else if (numeric) {
            sql.append(", CASE WHEN ? = 0 THEN 1 ELSE ? END")
        } else if (hasVersionColumn) {
            sql.append(", ?")
        }
        if (conjoined) sql.append(") on conflict (tenant_id, id)") else sql.append(") on conflict (id)")
        sql.append(" do update set data = excluded.data")
        if (writesDotNetType) sql.append(", \"mt_dotnet_type\" = excluded.\"mt_dotnet_type\"")
        if (writesLastModified) sql.append(", \"mt_last_modified\" = excluded.\"mt_last_modified\"")
        if (hierarchy) sql.append(", mt_doc_type = excluded.mt_doc_type")
        if (writesCorrelationId) sql.append(", correlation_id = excluded.correlation_id")
        if (writesCausationId) sql.append(", causation_id = excluded.causation_id")
        if (writesLastModifiedBy) sql.append(", last_modified_by = excluded.last_modified_by")
        if (writesHeaders) sql.append(", headers = excluded.headers")
        if (softDeletes) sql.append(", mt_deleted = excluded.mt_deleted, mt_deleted_at = excluded.mt_deleted_at")
        for (field in duplicated) sql.append(", ").appendQuotedIdentifier(field.column).append(" = excluded.").appendQuotedIdentifier(field.column)
        if (streamVersioned) {
            streamVersion(sql.append(", mt_version = CASE WHEN ? = 0 THEN "), "d.id", "d.mt_version + 1").append(" ELSE ? END")
            // Marten's looser guard for this case: a given revision is refused only when the stream is ahead of it
            if (guarded) streamVersion(sql.append(" where ? = 0 or "), "d.id", "0").append(" <= ?")
        } else if (numeric) {
            sql.append(", mt_version = CASE WHEN ? = 0 THEN d.mt_version + 1 ELSE ? END")
            if (guarded) sql.append(" where ? = 0 or d.mt_version < ?")
        } else if (hasVersionColumn) {
            sql.append(", \"mt_version\" = excluded.\"mt_version\"")
            if (guarded && optimistic) sql.append(" where d.mt_version = ?")
        }
        if (returnsRevision) sql.append(" returning mt_version")
        return sql.toString()
    }

    /**
     * Marten's `StreamVersionSubquery`: the version of the stream whose id is [id] (a parameter in `VALUES`, the
     * row's own id elsewhere), or [fallback] when there is no such stream. On a conjoined table the tenant is a
     * parameter (marten#6317), bound after the first revision of the expression.
     */
    private fun streamVersion(sql: SqlText, id: String, fallback: String): SqlText {
        val streams = streamsTable!!
        sql.append("COALESCE((select version from ").appendIdentifier(streams).append(" where ").appendIdentifier(streams).append(".id = ").appendFragment(id)
        if (conjoined) sql.append(" and ").appendIdentifier(streams).append(".tenant_id = ?")
        return sql.append("), ").appendFragment(fallback).append(")")
    }

    /** The columns every write fills after `data`, in the order [bindWritten] binds them. The version comes after. */
    private fun writtenColumns(sql: SqlText) {
        if (writesDotNetType) sql.append(", \"mt_dotnet_type\"")
        if (writesLastModified) sql.append(", \"mt_last_modified\"")
        if (hierarchy) sql.append(", mt_doc_type")
        if (writesCorrelationId) sql.append(", correlation_id")
        if (writesCausationId) sql.append(", causation_id")
        if (writesLastModifiedBy) sql.append(", last_modified_by")
        if (writesHeaders) sql.append(", headers")
        if (softDeletes) sql.append(", mt_deleted, mt_deleted_at")
        for (field in duplicated) sql.append(", ").appendQuotedIdentifier(field.column)
    }

    /** The values of [writtenColumns]: a parameter each, but the server's time and the two soft-delete columns, which a write resets. */
    private fun writtenValues(sql: SqlText) {
        if (writesDotNetType) sql.append(", ?")
        if (writesLastModified) sql.append(", transaction_timestamp()")
        if (hierarchy) sql.append(", ?")
        if (writesCorrelationId) sql.append(", ?")
        if (writesCausationId) sql.append(", ?")
        if (writesLastModifiedBy) sql.append(", ?")
        if (writesHeaders) sql.append(", ?::jsonb")
        if (softDeletes) sql.append(", false, null")
        for (field in duplicated) sql.append(", ").appendFragment(field.placeholder)
    }

    /**
     * The parameters of [writtenValues], and of an update's `set`, in their order: the class the document was stored
     * as, its alias in the hierarchy, and what the session carries.
     */
    private fun bindWritten(builder: CommandBuilder, document: T, session: StorageSession) {
        if (writesDotNetType) builder.bindString(document.javaClass.name)
        if (hierarchy) builder.bindString(mapping.aliasFor(document.javaClass))
        if (writesCorrelationId) builder.bindString(session.correlationId)
        if (writesCausationId) builder.bindString(session.causationId)
        if (writesLastModifiedBy) builder.bindString(session.lastModifiedBy)
        if (writesHeaders) builder.bindString(session.headersJson())
        // read after the document's JSON was made, so a member the session stamps is in the column as it is in the JSON
        for (field in duplicated) field.bind(builder, document)
    }

    /**
     * The document as it is stored: its JSON, after the session's values went onto the members mapped to them
     * (Marten's `ApplyToDocument`), so the JSON and the columns say the same and the session wins over what the
     * document carried.
     */
    private fun json(document: T, session: StorageSession): String {
        if (stamps) {
            stamp(correlationIdSetter, document, session.correlationId, MetadataColumn.CORRELATION_ID)
            stamp(causationIdSetter, document, session.causationId, MetadataColumn.CAUSATION_ID)
            stamp(lastModifiedBySetter, document, session.lastModifiedBy, MetadataColumn.LAST_MODIFIED_BY)
            headersSetter?.invoke(document, HashMap(session.headers))
        }
        return serializer.toJson(document)
    }

    /**
     * What [json] does to [document] for a write no session takes part in (a bulk insert, #40): the members a
     * session fills are emptied, so the JSON says what the columns say.
     */
    internal fun emptySessionMembers(document: T) {
        if (!stamps) return
        stamp(correlationIdSetter, document, null, MetadataColumn.CORRELATION_ID)
        stamp(causationIdSetter, document, null, MetadataColumn.CAUSATION_ID)
        stamp(lastModifiedBySetter, document, null, MetadataColumn.LAST_MODIFIED_BY)
        headersSetter?.invoke(document, HashMap<String, Any?>())
    }

    /**
     * Put the session's [value] onto the member mapped to [column]. A session that has none clears the member, as in
     * Marten, so the document never keeps the value of an earlier write; a member that cannot hold null says so.
     */
    private fun stamp(setter: ((Any, Any?) -> Unit)?, document: T, value: String?, column: MetadataColumn) {
        if (setter == null) return
        try {
            setter(document, value)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            if (value != null) throw e.targetException
            throw InvalidDocumentException(
                "$typeName.${mapping.metadataMember(column)} holds ${column.columnName} and does not take null, and the session that " +
                    "writes the document has no value for it. Make the member nullable (String? in Kotlin), or set the session's value")
        }
    }

    /** Marten's `BuildInsertSql`, without its `returning`: the affected-row count says whether the row went in. */
    private fun buildInsert(): String {
        val sql = SqlText().append("insert into ").appendIdentifier(mapping.tableName).append(" as d (")
        if (conjoined) sql.append("tenant_id, ")
        sql.append("id, data")
        writtenColumns(sql)
        if (hasVersionColumn) sql.append(", \"mt_version\"")
        sql.append(") values (")
        if (conjoined) sql.append("?, ")
        sql.append("?, ?::jsonb")
        writtenValues(sql)
        // a numeric revision starts at 1, as the upsert's does for a new row; a snapshot's at the version of its stream
        if (streamVersioned) streamVersion(sql.append(", "), "?", "1") else if (numeric) sql.append(", 1") else if (hasVersionColumn) sql.append(", ?")
        if (conjoined) sql.append(") on conflict (tenant_id, id) do nothing") else sql.append(") on conflict (id) do nothing")
        if (streamVersioned && returnsRevision) sql.append(" returning mt_version")
        return sql.toString()
    }

    /**
     * Marten's `BuildUpdateSql`: the affected-row count says whether the row was there and, for an optimistically
     * concurrent type, whether it still held the expected Guid version. A numeric update writes the next revision,
     * which nothing can refuse.
     */
    private fun buildUpdate(): String {
        val sql = SqlText().append("update ").appendIdentifier(mapping.tableName).append(" as d set data = ?::jsonb")
        if (writesDotNetType) sql.append(", \"mt_dotnet_type\" = ?")
        if (writesLastModified) sql.append(", \"mt_last_modified\" = transaction_timestamp()")
        if (hierarchy) sql.append(", mt_doc_type = ?")
        if (writesCorrelationId) sql.append(", correlation_id = ?")
        if (writesCausationId) sql.append(", causation_id = ?")
        if (writesLastModifiedBy) sql.append(", last_modified_by = ?")
        if (writesHeaders) sql.append(", headers = ?::jsonb")
        if (softDeletes) sql.append(", mt_deleted = false, mt_deleted_at = null")
        for (field in duplicated) sql.append(", ").appendQuotedIdentifier(field.column).append(" = ").appendFragment(field.placeholder)
        if (streamVersioned) streamVersion(sql.append(", mt_version = "), "d.id", "d.mt_version + 1")
        else if (numeric) sql.append(", mt_version = d.mt_version + 1")
        else if (hasVersionColumn) sql.append(", \"mt_version\" = ?")
        sql.append(" where d.id = ?")
        if (conjoined) sql.append(" and d.tenant_id = ?")
        if (optimistic) sql.append(" and d.mt_version = ?")
        if (returnsRevision) sql.append(" returning mt_version")
        return sql.toString()
    }

    /** Adds the table and the `where` that finds one row by its id (and its tenant) to a statement's opening words. */
    private fun byId(sql: SqlText): SqlText {
        sql.appendIdentifier(mapping.tableName).append(" as d where d.id = ?")
        if (conjoined) sql.append(" and d.tenant_id = ?")
        return sql
    }

    /**
     * Marten's `PatchOperation` statement (#39): the stored JSON through `mt_jsonb_patch`, and the metadata columns
     * Marten moves on a partial update (`ShouldUpdatePartials`): a new Guid version or the next revision, the time,
     * and the session's correlation id, causation id and user name where the table has them. Not the headers, and
     * not `mt_dotnet_type`. Nothing is checked: a patch has no concurrency guard, in Marten or here.
     *
     * The rows it reaches are Marten's `FilterDocuments` for a filter by id: the id, the session's tenant on a
     * conjoined table, a row that is not soft-deleted, and for a sub-class a row of that class ([typeAliases] of
     * them, each a parameter).
     */
    private fun buildPatch(typeAliases: Int): String {
        val sql = SqlText().append("update ").appendIdentifier(mapping.tableName).append(" as d set data = ")
            .appendIdentifier(patchFunction).append("(d.data, ?::jsonb)")
        if (numeric) sql.append(", mt_version = d.mt_version + 1") else if (hasVersionColumn) sql.append(", \"mt_version\" = ?")
        if (writesLastModified) sql.append(", \"mt_last_modified\" = transaction_timestamp()")
        if (writesCorrelationId) sql.append(", correlation_id = ?")
        if (writesCausationId) sql.append(", causation_id = ?")
        if (writesLastModifiedBy) sql.append(", last_modified_by = ?")
        return patchedRows(sql, typeAliases).toString()
    }

    /** The rows a patch by id reaches: the `where` of [buildPatch], and of the statement that refreshes the duplicated fields after it. */
    private fun patchedRows(sql: SqlText, typeAliases: Int): SqlText {
        sql.append(" where d.id = ?")
        if (conjoined) sql.append(" and d.tenant_id = ?")
        if (softDeletes) sql.append(" and d.mt_deleted = False")
        if (typeAliases > 0) {
            sql.append(" and (")
            for (i in 0 until typeAliases) {
                if (i > 0) sql.append(" or ")
                sql.append("d.mt_doc_type = ?")
            }
            sql.append(")")
        }
        return sql
    }

    /** The stored path of each duplicated field, beside it: what a patch's paths are compared with. */
    private val duplicatedPaths: List<String> = duplicated.map { it.member.storedNames.joinToString(".") }

    /**
     * Marten's `PatchOperation.applyUpdates` (marten#5295): the statement that follows a patch and fills, from the
     * patched document, the duplicated fields whose member the patch touched. A field is touched when its stored
     * path is one of [modifiedPaths], lies under one, or has one under it. Null when the patch touches none.
     */
    private fun buildPatchRefresh(modifiedPaths: Set<String>, typeAliases: Int): String? {
        var sql: SqlText? = null
        for (i in duplicated.indices) {
            val path = duplicatedPaths[i]
            if (modifiedPaths.none { pathsOverlap(path, it) }) continue
            if (sql == null) sql = SqlText().append("update ").appendIdentifier(mapping.tableName).append(" as d set ") else sql.append(", ")
            sql.appendFragment(duplicated[i].updateFragment)
        }
        return if (sql == null) null else patchedRows(sql, typeAliases).toString()
    }

    /** Marten's `pathsOverlap`: the same path, or one a prefix of the other up to a `.`. */
    private fun pathsOverlap(fieldPath: String, patchPath: String): Boolean {
        if (fieldPath.length == patchPath.length) return fieldPath == patchPath
        val shorter = if (fieldPath.length < patchPath.length) fieldPath else patchPath
        val longer = if (fieldPath.length < patchPath.length) patchPath else fieldPath
        return longer.startsWith(shorter) && longer[shorter.length] == '.'
    }

    /** Marten's `SubClassMapping.Aliases`: the sub-class's own alias and those of the sub-classes that extend it. */
    private fun buildSubClassPatches(): Map<Class<*>, SubClassPatch> {
        val patches = HashMap<Class<*>, SubClassPatch>()
        for (subClass in mapping.subClasses) {
            val aliases = mapping.subClasses.filter { subClass.documentType.isAssignableFrom(it.documentType) }.map { it.alias }.toTypedArray()
            patches[subClass.documentType] = SubClassPatch(buildPatch(aliases.size), aliases)
        }
        return patches
    }

    /** Marten's soft delete: a row that is already deleted is left as it is, with the time of its first delete. */
    private fun buildSoftDelete(): String {
        val sql = SqlText().append("update ").appendIdentifier(mapping.tableName)
            .append(" as d set mt_deleted = True, mt_deleted_at = now() where d.id = ?")
        if (conjoined) sql.append(" and d.tenant_id = ?")
        sql.append(" and d.mt_deleted = False")
        return sql.toString()
    }

    /** Marten's `UnSoftDelete` (#50): the row of one id, whether or not it is marked. */
    private fun buildUnDelete(): String {
        val sql = SqlText().append("update ").appendIdentifier(mapping.tableName)
            .append(" as d set mt_deleted = False, mt_deleted_at = NULL where d.id = ?")
        if (conjoined) sql.append(" and d.tenant_id = ?")
        return sql.toString()
    }

    /** Marten's `MetadataForAsync` statement: every metadata column the table has, for one id. */
    private fun buildMetadataSelect(): String {
        val sql = SqlText().append("select 1")
        if (conjoined) sql.append(", d.tenant_id")
        if (writesLastModified) sql.append(", d.mt_last_modified")
        if (hasVersionColumn) sql.append(", d.mt_version")
        if (writesDotNetType) sql.append(", d.mt_dotnet_type")
        if (mapping.hasMetadata(MetadataColumn.CREATED_AT)) sql.append(", d.mt_created_at")
        if (writesCorrelationId) sql.append(", d.correlation_id")
        if (writesCausationId) sql.append(", d.causation_id")
        if (writesLastModifiedBy) sql.append(", d.last_modified_by")
        if (writesHeaders) sql.append(", d.headers")
        if (hierarchy) sql.append(", d.mt_doc_type")
        if (softDeletes) sql.append(", d.mt_deleted, d.mt_deleted_at")
        sql.append(" from ").appendIdentifier(mapping.tableName).append(" as d where d.id = ?")
        if (conjoined) sql.append(" and d.tenant_id = ?")
        return sql.toString()
    }

    private fun bindId(builder: CommandBuilder, value: Any) {
        when (value) {
            is UUID -> builder.bindUuid(value)
            is String -> builder.bindString(value)
            is Int -> builder.bindInt(value)
            is Long -> builder.bindLong(value)
            else -> builder.bindObject(value) // a LocalDate, which the driver sends as a date
        }
    }

    /**
     * The document of the row [rs] is on. The columns read beside it choose its class (a hierarchy), give their
     * members the stored values, and tell the session the Guid version it will expect at the next write. [knownId]
     * is the id that was asked for, when one was.
     */
    private fun read(rs: ResultSet, session: StorageSession, knownId: Any?): T {
        val json = rs.getString(1)
        if (extras.isEmpty()) return serializer.fromJson(json, documentType)
        val values = arrayOfNulls<Any?>(extras.size)
        for (i in extras.indices) values[i] = value(rs, i + 2, extras[i])
        return build(json, values, session, knownId)
    }

    /** The document of [json] and the [values] of the columns read beside it, one per entry of [extras]. */
    private fun build(json: String, values: Array<Any?>, session: StorageSession, knownId: Any?): T {
        var type: Class<out T> = documentType
        for (i in extras.indices) {
            if (extras[i].column == MetadataColumn.DOCUMENT_TYPE) type = mapping.typeFor(values[i] as String? ?: DocumentMapping.BASE_ALIAS)
        }

        val document: T
        if (overlays == 0) {
            document = serializer.fromJson(json, type)
        } else {
            // the members the store cannot set get their values through the constructor
            val names = arrayOfNulls<String>(overlays)
            val given = arrayOfNulls<Any?>(overlays)
            var count = 0
            for (i in extras.indices) {
                val name = extras[i].jsonName ?: continue
                if (values[i] == null && !extras[i].keepsNull) continue
                names[count] = name
                given[count++] = values[i]
            }
            document = if (count == 0) serializer.fromJson(json, type) else serializer.fromJson(json, type, names, given, count)
        }
        for (i in extras.indices) {
            val extra = extras[i]
            if (extra.jsonName != null) continue
            val write = extra.member?.write ?: continue
            if (values[i] != null || extra.keepsNull) write(document, values[i])
        }
        if (optimistic) {
            val stored = values[versionSlot] as UUID?
            if (stored != null) session.versions.store(documentType, knownId ?: identity.idOf(document), stored)
        }
        return document
    }

    /** The value of [extra]'s column at [index], as its member takes it. */
    private fun value(rs: ResultSet, index: Int, extra: Extra): Any? = when (extra.column) {
        MetadataColumn.VERSION -> when {
            !numeric -> rs.getObject(index, UUID::class.java)
            versionTargetIsInt -> rs.getInt(index)
            else -> rs.getLong(index)
        }
        MetadataColumn.SOFT_DELETED -> rs.getBoolean(index)
        MetadataColumn.LAST_MODIFIED, MetadataColumn.CREATED_AT, MetadataColumn.SOFT_DELETED_AT -> {
            val at = rs.getObject(index, OffsetDateTime::class.java)
            if (at == null || extra.member?.type == OffsetDateTime::class.java) at else at.toInstant()
        }
        else -> rs.getString(index)
    }

    /** The value of [extra]'s column from the server's text output of it, as a field of a `row(…)` value carries it. */
    private fun value(text: String?, extra: Extra): Any? = when (extra.column) {
        MetadataColumn.VERSION -> when {
            !numeric -> text?.let(UUID::fromString)
            versionTargetIsInt -> text?.toInt() ?: 0
            else -> text?.toLong() ?: 0L
        }
        MetadataColumn.SOFT_DELETED -> text == "t" || text == "true"
        MetadataColumn.LAST_MODIFIED, MetadataColumn.CREATED_AT, MetadataColumn.SOFT_DELETED_AT -> {
            val at = text?.let(TIMESTAMPS::parse)
            if (at == null || extra.member?.type == OffsetDateTime::class.java) at else at.toInstant()
        }
        else -> text
    }

    override val selectAllSql: String = selectFrom().toString()

    override val selectorColumns: String = (listOf("id", "data") + extras.map { it.column.columnName }).joinToString(", ")

    override fun readSelected(rs: ResultSet, session: StorageSession): T = read(rs, session, null)

    override fun hasIdColumn(rs: ResultSet, first: Int): Boolean {
        val meta = rs.metaData
        val available = meta.columnCount - first + 1
        val withId = available < 1 || !isJson(meta.getColumnTypeName(first))
        val data = if (withId) first + 1 else first
        if (available < (if (withId) 2 else 1) + extras.size || !isJson(meta.getColumnTypeName(data))) {
            val given = (first..meta.columnCount).joinToString(", ") { meta.getColumnLabel(it) + " " + meta.getColumnTypeName(it) }
            throw wrongColumns("its columns are: " + given.ifEmpty { "none" })
        }
        return withId
    }

    override fun readColumns(rs: ResultSet, first: Int, withId: Boolean, session: StorageSession): T {
        val data = if (withId) first + 1 else first
        val json = rs.getString(data) ?: throw noData()
        if (extras.isEmpty()) return serializer.fromJson(json, documentType)
        val values = arrayOfNulls<Any?>(extras.size)
        for (i in extras.indices) values[i] = value(rs, data + 1 + i, extras[i])
        return build(json, values, session, null)
    }

    override fun readFields(fields: List<String?>, session: StorageSession): T {
        // with the id, or one field fewer without it; more fields than the list are left unread, as columns are
        val data = when {
            fields.size >= 2 + extras.size -> 1
            fields.size == 1 + extras.size -> 0
            else -> throw wrongColumns("a row value has ${fields.size} field(s)")
        }
        val json = fields[data] ?: throw noData()
        if (!json.trimStart().startsWith("{")) throw wrongColumns("the data field of a row value with ${fields.size} field(s) is not a JSON object")
        if (extras.isEmpty()) return serializer.fromJson(json, documentType)
        val values = arrayOfNulls<Any?>(extras.size)
        for (i in extras.indices) values[i] = value(fields[data + 1 + i], extras[i])
        return build(json, values, session, null)
    }

    private fun isJson(typeName: String?): Boolean = typeName.equals("jsonb", ignoreCase = true) || typeName.equals("json", ignoreCase = true)

    /** Names only: the columns the type needs and what the SQL gave, never a value of a row. */
    private fun wrongColumns(given: String): IllegalArgumentException = IllegalArgumentException(
        "A $typeName is read from the columns $selectorColumns, or from ${selectorColumns.removePrefix("id, ")} with no id, in that order: $given")

    private fun noData(): IllegalArgumentException = IllegalArgumentException(
        "A $typeName is read from the columns $selectorColumns, or from ${selectorColumns.removePrefix("id, ")} with no id, in that order: " +
            "the data of a row is null")

    override fun loadHandler(id: Any, session: StorageSession): QueryHandler<T> {
        val value = identity.columnValue(id)
        val tenantId = session.tenantId
        return object : QueryHandler<T> {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(loadSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
                bindId(builder, value)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun handle(rs: ResultSet, index: Int): T? = if (rs.next()) read(rs, session, id) else null
        }
    }

    override fun loadManyHandler(ids: Collection<Any>, session: StorageSession): QueryHandler<List<T>> {
        val values: Array<String?> = arrayOfNulls(ids.size)
        var i = 0
        for (id in ids) values[i++] = identity.columnValue(id).toString()
        val tenantId = session.tenantId
        return object : QueryHandler<List<T>> {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(loadManySql) // sql-gate: text written once by SqlText from the mapping's table name and literals
                builder.bindObject(values)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun handle(rs: ResultSet, index: Int): List<T> {
                val documents = ArrayList<T>(values.size)
                while (rs.next()) documents.add(read(rs, session, null))
                return documents
            }
        }
    }

    /** The Guid version [document] carries in its version member, or null when it has no member or the member is empty. */
    private fun ownVersion(document: T): UUID? {
        val own = versionMember?.read?.invoke(document) as? UUID ?: return null
        return if (own.mostSignificantBits == 0L && own.leastSignificantBits == 0L) null else own
    }

    /** The numeric revision [document] carries in its version member: 0 when it has no member or the member is not set. */
    private fun ownRevision(document: T): Long = (versionMember?.read?.invoke(document) as? Number)?.toLong() ?: 0L

    /**
     * The Guid version a write of [document] expects: Marten's `storeEntity`. The document's own member when it
     * holds one, which the session then remembers; else what the session loaded or last wrote; else null, which no
     * stored row matches.
     */
    private fun expectedVersion(document: T, id: Any, session: StorageSession): UUID? {
        val own = ownVersion(document)
        if (own != null) session.versions.store(documentType, id, own)
        return own ?: session.versions.versionFor(documentType, id)
    }

    override fun upsert(document: T, session: StorageSession): StorageOperation = when (mode) {
        ConcurrencyMode.OFF -> Upsert(document, session, upsertSql, false, 0L, null, false)
        // Marten's Overwrite takes no revision from the document: with the checks off it writes the next one
        ConcurrencyMode.NUMERIC ->
            if (session.checksConcurrency) Upsert(document, session, upsertSql, true, ownRevision(document), null, false)
            else Upsert(document, session, overwriteSql, false, 0L, null, false)
        ConcurrencyMode.OPTIMISTIC ->
            if (session.checksConcurrency) Upsert(document, session, upsertSql, true, 0L, expectedVersion(document, identity.idOf(document), session), false)
            else Upsert(document, session, overwriteSql, false, 0L, null, false)
    }

    override fun upsert(document: T, session: StorageSession, revision: Long, ignoreConcurrencyViolation: Boolean): StorageOperation {
        require(revision >= 0) { "A revision is 0 (the next one) or positive, not $revision" }
        require(numeric || revision == 0L) { "$typeName is not stored with numeric revisions, so it cannot be written at revision $revision" }
        if (!numeric) return upsert(document, session)
        return Upsert(document, session, upsertSql, true, revision, null, ignoreConcurrencyViolation)
    }

    override fun upsert(document: T, session: StorageSession, expectedVersion: UUID): StorageOperation {
        require(optimistic) { "$typeName is not stored with optimistic concurrency, so there is no version to expect" }
        session.versions.store(documentType, identity.idOf(document), expectedVersion)
        return Upsert(document, session, upsertSql, true, 0L, expectedVersion, false)
    }

    override fun versionFor(document: T, session: StorageSession): UUID? = session.versions.versionFor(documentType, identity.idOf(document))

    override fun insert(document: T, session: StorageSession): StorageOperation = Insert(document, session)

    override fun update(document: T, session: StorageSession): StorageOperation {
        // Marten's Update is guarded by the Guid version whatever the session's checks: only store overwrites (#38)
        val guarded = optimistic
        val expected = if (guarded) expectedVersion(document, identity.idOf(document), session) else null
        return Update(document, session, updateSql, guarded, expected)
    }

    override fun <S : T> patchAs(type: Class<S>, id: Any, session: StorageSession): DocumentPatch<S> {
        if (type == documentType) return Patch(type, identity.columnValue(id), session, patchSql, null)
        val subClass = subClassPatches[type] ?: throw IllegalArgumentException(
            "${type.name} is not stored in the table of ${documentType.name}: it is neither that type nor a sub-class of its hierarchy")
        return Patch(type, identity.columnValue(id), session, subClass.sql, subClass.aliases)
    }

    /**
     * Marten's `PatchOperation`, with the actions of its `PatchExpression<T>`. The new Guid version is made here, so
     * writing the command twice gives the same command. The session's correlation id, causation id and user name
     * are read when the command is written, as Marten reads them. Nothing comes back: the affected-row count is not
     * looked at, and neither the identity map nor the versions the session knows are touched, as in Marten.
     */
    private inner class Patch<S : T>(
        type: Class<S>,
        private val id: Any,
        private val session: StorageSession,
        private val sql: String,
        private val aliases: Array<String>?,
    ) : PatchActions<S>(type, serializer), DocumentPatch<S> {
        override val patchedType: Class<S> get() = documentType
        private val tenantId = session.tenantId
        private val version: UUID? = if (hasVersionColumn && !numeric) SequentialGuid.nextPostgresOrder() else null

        override fun configureCommand(builder: CommandBuilder) {
            builder.appendTemplate(sql) // sql-gate: one of this storage's own statements, written once by SqlText from the mapping's table name, the store's function name and literals
            builder.bindString(patchSet())
            if (version != null) builder.bindUuid(version)
            if (writesCorrelationId) builder.bindString(session.correlationId)
            if (writesCausationId) builder.bindString(session.causationId)
            if (writesLastModifiedBy) builder.bindString(session.lastModifiedBy)
            bindId(builder, id)
            if (conjoined) builder.bindString(tenantId)
            if (aliases != null) for (alias in aliases) builder.bindString(alias)
            if (duplicated.isEmpty()) return
            // the duplicated fields the patch touched, filled from the document as the patch left it: a second statement of this operation
            val refresh = buildPatchRefresh(modifiedPaths, aliases?.size ?: 0) ?: return
            builder.startNewCommand()
            builder.appendTemplate(refresh) // sql-gate: written by SqlText from the mapping's table name, the duplicated fields' own fragments (member names as escaped literals, column types from configuration) and literals
            bindId(builder, id)
            if (conjoined) builder.bindString(tenantId)
            if (aliases != null) for (alias in aliases) builder.bindString(alias)
        }

        override fun toString(): String = "Patch(${documentType.name})"
    }

    override fun delete(id: Any, session: StorageSession): StorageOperation = deletion(id, session, deleteSql)

    override fun hardDelete(id: Any, session: StorageSession): StorageOperation = deletion(id, session, hardDeleteSql)

    override fun unDelete(id: Any, session: StorageSession): StorageOperation =
        if (unDeleteSql == null) super.unDelete(id, session) else deletion(id, session, unDeleteSql)

    private fun deletion(id: Any, session: StorageSession, sql: String): StorageOperation {
        val value = identity.columnValue(id)
        val tenantId = session.tenantId
        return object : StorageOperation {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(sql) // sql-gate: one of this storage's own statements, written once by SqlText from the mapping's table name and literals
                bindId(builder, value)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = sem.table == mapping.tableName.name.value
        }
    }

    /**
     * Marten's `Delete(entity)` on an `ISoftDeleted` document: the instance says it is deleted from the call on. A
     * document that already says so is left alone, since the statement leaves such a row alone too (marten#6313).
     */
    override fun deleting(document: T) {
        if (!softDeletes) return
        val deleted = deletedMember ?: return
        if (deleted.read(document) == true) return
        deleted.write?.invoke(document, true)
        val at = deletedAtMember ?: return
        val write = at.write ?: return
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        if (at.type == OffsetDateTime::class.java) write(document, now) else write(document, now.toInstant())
    }

    override fun metadataHandler(id: Any, session: StorageSession): QueryHandler<DocumentMetadata> {
        val value = identity.columnValue(id)
        val tenantId = session.tenantId
        return object : QueryHandler<DocumentMetadata> {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(metadataSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
                bindId(builder, value)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun handle(rs: ResultSet, index: Int): DocumentMetadata? {
                if (!rs.next()) return null
                var i = 2
                val tenant = if (conjoined) rs.getString(i++) else null
                val lastModified = if (writesLastModified) instant(rs, i++) else null
                var version: UUID? = null
                var revision = 0L
                if (hasVersionColumn) {
                    if (numeric) revision = rs.getLong(i++) else version = rs.getObject(i++, UUID::class.java)
                }
                val dotNetType = if (writesDotNetType) rs.getString(i++) else null
                val createdAt = if (mapping.hasMetadata(MetadataColumn.CREATED_AT)) instant(rs, i++) else null
                val correlationId = if (writesCorrelationId) rs.getString(i++) else null
                val causationId = if (writesCausationId) rs.getString(i++) else null
                val lastModifiedBy = if (writesLastModifiedBy) rs.getString(i++) else null
                val headers = if (writesHeaders) rs.getString(i++) else null
                val documentType = if (hierarchy) rs.getString(i++) else null
                var deleted = false
                var deletedAt: Instant? = null
                if (softDeletes) {
                    deleted = rs.getBoolean(i++)
                    deletedAt = instant(rs, i)
                }
                @Suppress("UNCHECKED_CAST")
                val headerMap: Map<String, Any?> =
                    if (headers == null) emptyMap() else serializer.fromJson(headers, Map::class.java) as Map<String, Any?>
                return DocumentMetadata(id, version, revision, lastModified, createdAt, dotNetType, documentType, deleted, deletedAt,
                    tenant, correlationId, causationId, lastModifiedBy, headerMap)
            }
        }
    }

    private fun instant(rs: ResultSet, index: Int): Instant? = rs.getObject(index, OffsetDateTime::class.java)?.toInstant()

    override fun existsHandler(id: Any, session: StorageSession): QueryHandler<Boolean> {
        val value = identity.columnValue(id)
        val tenantId = session.tenantId
        return object : QueryHandler<Boolean> {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(existsSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
                bindId(builder, value)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun handle(rs: ResultSet, index: Int): Boolean = rs.next() && rs.getBoolean(1)
        }
    }

    /** The message of a refused numeric write: JasperFx's, without the .NET member names. Never a revision. */
    private fun revisionRefused(id: Any): ConcurrencyException = ConcurrencyException(
        "Optimistic concurrency check failed for $typeName #$id. This document uses numeric revisions: a revision other than 0 is written " +
            "as it is, and only over a lower stored one. Store the document with its revision at 0 to write the next revision, or load it again",
        documentType, id)

    /**
     * What every write shares: the document, read when the command is written; the Guid version it puts, made once;
     * what an error names; and what a write that went through leaves on the session and on the document, once its
     * transaction has committed ([AfterCommit]): a save that rolled back leaves both as they were.
     */
    private abstract inner class Write(protected val document: T, protected val session: StorageSession) : StorageOperation, AfterCommit {
        protected val tenantId: String = session.tenantId
        protected val version: UUID? = if (numeric || !hasVersionColumn) null else UUID.randomUUID()

        /** What the statement did, kept for [committed]: nothing, the Guid version went in, or the revision that did. */
        private var outcome: Long = NOTHING

        override val returnsRows: Boolean get() = returnsRevision

        override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = sem.table == mapping.tableName.name.value

        /** By its id, in an error on its own table: a snapshot has the id of its stream, whose key an error on `mt_streams` names too (#49). */
        override fun identifies(sem: ServerErrorMessage): Boolean =
            couldHaveRaised(sem) && sem.detail?.contains(identity.columnValue(identity.idOf(document)).toString()) == true

        /**
         * Marten's `ClosedShapeOperationExceptionTransform`: a unique violation on the type's table is a
         * `DocumentAlreadyExistsException` for this document. A unique index refused the write (#42); the primary
         * key never raises one here, since an insert answers a stored id with no row.
         */
        override fun transform(e: PSQLException): Throwable? =
            if (isUniqueViolation(e)) DocumentAlreadyExistsException("Document already exists $typeName: ${identity.idOf(document)}", e, documentType, identity.idOf(document))
            else null

        /** The same when the save wrote several documents of the type and the error does not say which: no id. */
        override fun transformShared(e: PSQLException): Throwable? =
            if (isUniqueViolation(e)) DocumentAlreadyExistsException(
                "Document already exists $typeName: the unique index ${e.serverErrorMessage?.constraint} refused one of the documents of this type in the save", e, documentType, null)
            else null

        private fun isUniqueViolation(e: PSQLException): Boolean =
            e.sqlState == SqlStates.UNIQUE_VIOLATION && e.serverErrorMessage?.table == mapping.tableName.name.value

        /** The Guid version went in: after the commit the session expects it next, and a settable version member holds it. */
        protected fun wroteVersion() {
            if (optimistic) outcome = GUID_VERSION
        }

        /** The numeric [revision] went in: after the commit a settable version member holds it. */
        protected fun wroteRevision(revision: Long) {
            outcome = revision
        }

        /** The statement wrote nothing, on this attempt. */
        protected fun wroteNothing() {
            outcome = NOTHING
        }

        override fun committed() {
            val landed = outcome
            outcome = NOTHING
            if (landed == NOTHING) return
            if (landed == GUID_VERSION) {
                session.versions.store(documentType, identity.idOf(document), version!!)
                versionMember?.write?.invoke(document, version)
            } else {
                val write = versionTarget?.write ?: return
                if (versionTargetIsInt) write(document, landed.toInt()) else write(document, landed)
            }
        }
    }

    /** Marten's `InsertOperation`. */
    private inner class Insert(document: T, session: StorageSession) : Write(document, session) {
        // only a snapshot's insert returns its revision: any other numeric insert writes 1
        override val returnsRows: Boolean get() = streamVersioned && returnsRevision

        override fun configureCommand(builder: CommandBuilder) {
            val id = identity.columnValue(identity.idOf(document))
            builder.appendTemplate(insertSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
            if (conjoined) builder.bindString(tenantId)
            bindId(builder, id)
            builder.bindString(json(document, session))
            bindWritten(builder, document, session)
            if (version != null) builder.bindUuid(version)
            if (streamVersioned) {
                bindId(builder, id)
                if (conjoined) builder.bindString(tenantId)
            }
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (returnsRows) {
                val rs = result.resultSet
                if (rs != null && rs.next()) {
                    wroteRevision(rs.getLong(1))
                } else {
                    wroteNothing()
                    failures.add(DocumentAlreadyExistsException(documentType, identity.idOf(document)))
                }
                return
            }
            if (result.updateCount == 0L) {
                wroteNothing()
                failures.add(DocumentAlreadyExistsException(documentType, identity.idOf(document)))
            } else if (numeric && !streamVersioned) {
                wroteRevision(1L)
            } else {
                wroteVersion()
            }
        }
    }

    /** Marten's `UpdateOperation`. */
    private inner class Update(
        document: T,
        session: StorageSession,
        private val sql: String,
        private val guarded: Boolean,
        private val expected: UUID?,
    ) : Write(document, session) {
        override fun configureCommand(builder: CommandBuilder) {
            builder.appendTemplate(sql) // sql-gate: one of this storage's own statements, written once by SqlText from the mapping's table name and literals
            builder.bindString(json(document, session))
            bindWritten(builder, document, session)
            if (version != null) builder.bindUuid(version)
            if (streamVersioned && conjoined) builder.bindString(tenantId)
            bindId(builder, identity.columnValue(identity.idOf(document)))
            if (conjoined) builder.bindString(tenantId)
            if (guarded) builder.bindUuid(expected)
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (returnsRevision) {
                val rs = result.resultSet
                if (rs != null && rs.next()) {
                    wroteRevision(rs.getLong(1))
                } else {
                    wroteNothing()
                    failures.add(NonExistentDocumentException(documentType, identity.idOf(document)))
                }
                return
            }
            if (result.updateCount != 0L) {
                wroteVersion()
                return
            }
            wroteNothing()
            // a guarded update cannot tell a missing row from a changed one: Marten reports the concurrency failure
            val id = identity.idOf(document)
            failures.add(if (guarded) ConcurrencyException(documentType, id) else NonExistentDocumentException(documentType, id))
        }
    }

    /**
     * Marten's `UpsertOperation` and `OverwriteOperation`: one statement, one row. [revision] is the numeric revision
     * asked for (0 is the next one) and [expected] the Guid version the guard looks for; both are fixed when the
     * operation is created.
     */
    private inner class Upsert(
        document: T,
        session: StorageSession,
        private val sql: String,
        private val guarded: Boolean,
        private val revision: Long,
        private val expected: UUID?,
        private val ignoreConcurrencyViolation: Boolean,
    ) : Write(document, session) {
        override fun configureCommand(builder: CommandBuilder) {
            // read when the command is written, so the document goes as it is at the save
            val id = identity.idOf(document)
            builder.appendTemplate(sql) // sql-gate: one of this storage's own statements, written once by SqlText from the mapping's table name and literals
            if (conjoined) builder.bindString(tenantId)
            bindId(builder, identity.columnValue(id))
            builder.bindString(json(document, session))
            bindWritten(builder, document, session)
            if (streamVersioned) {
                // each of the three expressions: the revision, what finds the stream, the revision again
                builder.bindLong(revision)
                bindId(builder, identity.columnValue(id))
                if (conjoined) builder.bindString(tenantId)
                builder.bindLong(revision)
                repeat(if (guarded) 2 else 1) {
                    builder.bindLong(revision)
                    if (conjoined) builder.bindString(tenantId)
                    builder.bindLong(revision)
                }
            } else if (numeric) {
                repeat(4) { builder.bindLong(revision) }
                if (guarded) repeat(2) { builder.bindLong(revision) }
            } else if (version != null) {
                builder.bindUuid(version)
                if (guarded) builder.bindUuid(expected)
            }
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (returnsRevision) {
                val rs = result.resultSet
                if (rs != null && rs.next()) wroteRevision(rs.getLong(1)) else refused(failures)
                return
            }
            if (result.updateCount == 1L) {
                wroteVersion()
                return
            }
            if (guarded && result.updateCount == 0L) {
                refused(failures)
            } else {
                wroteNothing()
                failures.add(CommandException(
                    "The upsert into ${mapping.tableName.qualifiedName} of #${identity.idOf(document)} affected ${result.updateCount} rows", null))
            }
        }

        private fun refused(failures: MutableList<Throwable>) {
            wroteNothing()
            if (ignoreConcurrencyViolation) return
            val id = identity.idOf(document)
            failures.add(if (numeric) revisionRefused(id) else ConcurrencyException(documentType, id))
        }
    }
}
