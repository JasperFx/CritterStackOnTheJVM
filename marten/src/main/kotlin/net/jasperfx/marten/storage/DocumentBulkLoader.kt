package net.jasperfx.marten.storage

import net.jasperfx.events.SequentialGuid
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.BulkInsertMode
import net.jasperfx.marten.DeleteStyle
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.MetadataColumn
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.BinaryCopy
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import org.postgresql.util.PSQLException
import java.nio.charset.StandardCharsets
import java.sql.Connection
import java.sql.SQLException
import java.time.LocalDate
import java.util.UUID

/** What a [DocumentBulkLoader] sends through: the bulk insert that owns the connection, and reports each statement. */
internal interface BulkStatements {
    /** Run [sql], one or more statements written in code with no parameter, in one round trip. */
    fun execute(connection: Connection, sql: String)

    /** Start the `COPY` statement [sql]. */
    fun copy(connection: Connection, sql: String): BinaryCopy
}

/**
 * Loads documents into the table of one mapping through `COPY` (#40): Marten's `ClosedShapeBulkLoader`. One per
 * mapped type, holding the statements of its table, written once. A hierarchy has one, which its sub-classes share.
 *
 * **The statements** are Marten 10.7.0's, by [BulkInsertMode]:
 * - **Inserts only**: `COPY <table> (…) FROM STDIN BINARY`, straight into the document table. A stored id fails it.
 * - **The other three** copy into a temporary table first, `create temporary table <table>_temp … as select * from
 *   <table> limit 0`, with `mt_expected_version` added for a type that has a version, and then move the rows:
 *   - **Ignore duplicates**: `insert into <table> (…) (select … from <temp>) on conflict (<key>) do nothing`.
 *   - **Overwrite existing**: the same insert ending `do update set data = excluded.data, …`.
 *   - **Overwrite if the version matches**: `update <table> … from <temp> source where source.id = target.id and
 *     target.mt_version = source.mt_expected_version`, then the insert of ignore duplicates for the new ids. The
 *     expected version is the document's own version member, read before anything is written; a document without
 *     one (no member, an empty Guid, a revision of 0 or less) overwrites nothing. A type with no version column at
 *     all is loaded as overwrite existing.
 *
 * **Where the statements differ from Marten's**, each for a reason the JVM has:
 * - The temporary table is `on commit drop`, and dropped once its rows are moved. Marten leaves it to Npgsql's reset
 *   of a pooled connection; a JDBC pool does not reset one.
 * - `mt_last_modified` is the server's `transaction_timestamp()`, the rule `store` follows: the copy leaves the
 *   column to its default, and an overwrite sets it. Marten copies the client's clock, read once per row.
 * - The columns a session fills (`correlation_id`, `causation_id`, `last_modified_by`, `headers`) and the two
 *   soft-delete columns are not copied: an insert leaves them to their defaults, which are what Marten copies (null,
 *   and not deleted), and an overwrite sets them to the same.
 * - Overwrite existing does not run Marten's second statement, the insert of ignore duplicates: after the upsert
 *   every row of the temporary table is stored, so it can add nothing.
 *
 * **The row** has what `store` writes in a session with no correlation id, causation id, user name or headers: the
 * tenant on a conjoined table, the id, the JSON of the document as it is when its row is written, with the members
 * a session fills emptied first as `store` empties them, the class it was stored as, its alias in a hierarchy, and a
 * new Guid version or the revision 1. Marten gives every bulk-written row revision 1, an overwrite included, and so
 * does this.
 */
internal class DocumentBulkLoader<T : Any>(
    private val mapping: DocumentMapping<T>,
    private val serializer: StoreSerializer,
    /** What the storage does to a document before a write with no session serializes it. */
    private val beforeSerialize: (T) -> Unit,
    /** The type's duplicated fields (#42): a column of the copy each, filled from the document as a session's write fills it. */
    private val duplicated: List<DuplicatedField> = emptyList(),
) {
    private val identity = mapping.identity
    private val conjoined = mapping.tenancyStyle == TenancyStyle.CONJOINED
    private val numeric = mapping.useNumericRevisions
    private val hierarchy = mapping.isHierarchy
    private val softDeletes = mapping.deleteStyle == DeleteStyle.SOFT_DELETE
    private val hasVersionColumn = mapping.hasMetadata(MetadataColumn.VERSION)
    private val writesDotNetType = mapping.hasMetadata(MetadataColumn.DOTNET_TYPE)
    private val writesLastModified = mapping.hasMetadata(MetadataColumn.LAST_MODIFIED)
    private val versionMember: DocumentMember? = mapping.version

    /** Marten's `needsExpectedVersion`: the temporary table carries the version each document expects. */
    private val expectsVersion = hasVersionColumn

    private val temp: Identifier = tempTableName(mapping.tableName.name.value)

    /** The values of a row copied into the document table; the temporary table takes one more when [expectsVersion]. */
    private val fields: Int =
        (if (conjoined) 1 else 0) + 2 + (if (writesDotNetType) 1 else 0) + (if (hasVersionColumn) 1 else 0) + (if (hierarchy) 1 else 0) + duplicated.size

    private val copyTableSql: String = copyInto(SqlText().append("COPY ").appendIdentifier(mapping.tableName), false)
    private val copyTempSql: String = copyInto(SqlText().append("COPY ").appendIdentifier(temp), expectsVersion)
    private val createTempSql: String = buildCreateTemp()
    private val ignoreDuplicatesSql: String = dropTemp(copyNew(SqlText()))
    private val overwriteSql: String = dropTemp(buildOverwrite())
    private val overwriteIfVersionMatchesSql: String = if (expectsVersion) dropTemp(copyNew(buildVersionedUpdate().append("; "))) else overwriteSql

    /** The type whose table this loads: a hierarchy's own type for its sub-classes too. */
    val documentType: Class<T> get() = mapping.documentType

    private val primaryKeyName: String = DocumentTables.primaryKeyName(mapping)

    /** True when [e] is the table's primary key refusing an id that is already there. */
    fun isDuplicateId(e: SQLException): Boolean =
        e.sqlState == UNIQUE_VIOLATION && (e as? PSQLException)?.serverErrorMessage?.constraint == primaryKeyName

    /** True when a save puts the version it wrote onto the document: [load] then answers the versions for [committed]. */
    private val writesVersionMember = versionMember?.write != null

    /** The columns a copy fills, in the order [write] writes them. */
    private fun columns(sql: SqlText): SqlText {
        if (conjoined) sql.append("tenant_id, ")
        sql.append("id, data")
        if (writesDotNetType) sql.append(", \"mt_dotnet_type\"")
        if (hasVersionColumn) sql.append(", \"mt_version\"")
        if (hierarchy) sql.append(", mt_doc_type")
        for (field in duplicated) sql.append(", ").appendQuotedIdentifier(field.column)
        return sql
    }

    private fun copyInto(sql: SqlText, withExpectedVersion: Boolean): String {
        columns(sql.append(" ("))
        if (withExpectedVersion) sql.append(", \"mt_expected_version\"")
        return sql.append(") FROM STDIN BINARY").toString()
    }

    /** Marten's `CreateTempTableForCopying`, with `on commit drop`. */
    private fun buildCreateTemp(): String {
        val sql = SqlText().append("create temporary table ").appendIdentifier(temp).append(" on commit drop as select * from ")
            .appendIdentifier(mapping.tableName).append(" limit 0")
        if (expectsVersion) {
            sql.append("; alter table ").appendIdentifier(temp)
            if (numeric) sql.append(" add column \"mt_expected_version\" bigint") else sql.append(" add column \"mt_expected_version\" uuid")
        }
        return sql.toString()
    }

    private fun conflictTarget(sql: SqlText): SqlText = if (conjoined) sql.append("on conflict (tenant_id, id)") else sql.append("on conflict (id)")

    /** Marten's `CopyNewDocumentsFromTempTable`: the rows whose id is not stored yet. */
    private fun copyNew(sql: SqlText): SqlText {
        columns(sql.append("insert into ").appendIdentifier(mapping.tableName).append(" ("))
        columns(sql.append(") (select ")).append(" from ").appendIdentifier(temp).append(") ")
        return conflictTarget(sql).append(" do nothing")
    }

    /** Marten's `OverwriteDuplicatesFromTempTable`. */
    private fun buildOverwrite(): SqlText {
        val sql = SqlText().append("insert into ").appendIdentifier(mapping.tableName).append(" (")
        columns(sql)
        columns(sql.append(") (select ")).append(" from ").appendIdentifier(temp).append(") ")
        conflictTarget(sql).append(" do update set data = excluded.data")
        if (writesDotNetType) sql.append(", \"mt_dotnet_type\" = excluded.\"mt_dotnet_type\"")
        if (hasVersionColumn) sql.append(", \"mt_version\" = excluded.\"mt_version\"")
        if (hierarchy) sql.append(", mt_doc_type = excluded.mt_doc_type")
        for (field in duplicated) sql.append(", ").appendQuotedIdentifier(field.column).append(" = excluded.").appendQuotedIdentifier(field.column)
        return notCopied(sql)
    }

    /** Marten's `UpdateExistingByVersionFromTempTable`: only the rows whose stored version is the one the document expects. */
    private fun buildVersionedUpdate(): SqlText {
        val sql = SqlText().append("update ").appendIdentifier(mapping.tableName).append(" as target set data = source.data")
        if (writesDotNetType) sql.append(", \"mt_dotnet_type\" = source.\"mt_dotnet_type\"")
        sql.append(", \"mt_version\" = source.\"mt_version\"")
        if (hierarchy) sql.append(", mt_doc_type = source.mt_doc_type")
        for (field in duplicated) sql.append(", ").appendQuotedIdentifier(field.column).append(" = source.").appendQuotedIdentifier(field.column)
        notCopied(sql).append(" from ").appendIdentifier(temp).append(" as source where source.id = target.id")
        if (conjoined) sql.append(" and source.tenant_id = target.tenant_id")
        return sql.append(" and target.mt_version = source.mt_expected_version")
    }

    /**
     * What an overwrite sets in the columns the copy does not carry: the server's time, nothing for what a session
     * would have filled, and a row that is not deleted. An inserted row has the same from the columns' defaults.
     */
    private fun notCopied(sql: SqlText): SqlText {
        if (writesLastModified) sql.append(", \"mt_last_modified\" = transaction_timestamp()")
        if (mapping.hasMetadata(MetadataColumn.CORRELATION_ID)) sql.append(", correlation_id = null")
        if (mapping.hasMetadata(MetadataColumn.CAUSATION_ID)) sql.append(", causation_id = null")
        if (mapping.hasMetadata(MetadataColumn.LAST_MODIFIED_BY)) sql.append(", last_modified_by = null")
        if (mapping.hasMetadata(MetadataColumn.HEADERS)) sql.append(", headers = null")
        if (softDeletes) sql.append(", mt_deleted = false, mt_deleted_at = null")
        return sql
    }

    private fun dropTemp(sql: SqlText): String = sql.append("; drop table ").appendIdentifier(temp).toString()

    /**
     * Load [documents], which all belong in this loader's table and have their ids, on [connection], inside the bulk
     * insert's transaction. A `COPY` takes [batchSize] documents; the last takes what is left.
     *
     * Answers the Guid version written for each document, in their order, when the type has a settable version
     * member, for [committed]; else null.
     */
    @Throws(SQLException::class)
    fun load(connection: Connection, tenantId: String, documents: List<Any>, mode: BulkInsertMode, batchSize: Int, statements: BulkStatements): Array<UUID?>? {
        val direct = mode == BulkInsertMode.INSERTS_ONLY
        val withExpectedVersion = !direct && expectsVersion
        val versions: Array<UUID?>? = if (writesVersionMember && !numeric) arrayOfNulls(documents.size) else null
        val tenant = if (conjoined) tenantId.toByteArray(StandardCharsets.UTF_8) else null

        if (!direct) statements.execute(connection, createTempSql)
        val copySql = if (direct) copyTableSql else copyTempSql
        var at = 0
        while (at < documents.size) {
            val until = minOf(documents.size, at + batchSize)
            val copy = statements.copy(connection, copySql)
            try {
                for (i in at until until) {
                    val version = if (hasVersionColumn && !numeric) SequentialGuid.nextPostgresOrder() else null
                    if (versions != null) versions[i] = version
                    @Suppress("UNCHECKED_CAST")
                    write(copy, documents[i] as T, tenant, version, withExpectedVersion)
                }
                copy.complete()
            } catch (e: Throwable) {
                copy.cancel(e)
                throw e
            }
            at = until
        }
        if (!direct) statements.execute(connection, when (mode) {
            BulkInsertMode.IGNORE_DUPLICATES -> ignoreDuplicatesSql
            BulkInsertMode.OVERWRITE_EXISTING -> overwriteSql
            else -> overwriteIfVersionMatchesSql
        })
        return versions
    }

    /** One row, in the order of [columns]. The document is serialized here, so it goes as it is at this moment. */
    private fun write(copy: BinaryCopy, document: T, tenant: ByteArray?, version: UUID?, withExpectedVersion: Boolean) {
        copy.startRow(if (withExpectedVersion) fields + 1 else fields)
        if (tenant != null) copy.writeText(tenant)
        when (val id = identity.columnValue(identity.idOf(document))) {
            is UUID -> copy.writeUuid(id)
            is String -> copy.writeText(id)
            is Int -> copy.writeInt(id)
            is Long -> copy.writeLong(id)
            is LocalDate -> copy.writeDate(id)
            else -> throw IllegalStateException("The id of a ${mapping.documentType.name} is a ${id.javaClass.name}, which has no column type")
        }
        beforeSerialize(document)
        copy.writeJsonb(serializer.toJsonBytes(document))
        if (writesDotNetType) copy.writeText(document.javaClass.name)
        if (hasVersionColumn) {
            // Marten's bulk insert gives every row revision 1, a row it overwrites included
            if (!numeric) copy.writeUuid(version!!) else if (mapping.revisionIsInt) copy.writeInt(1) else copy.writeLong(1L)
        }
        if (hierarchy) copy.writeText(mapping.aliasFor(document.javaClass))
        for (field in duplicated) field.copy(copy, document)
        if (withExpectedVersion) {
            val own = versionMember?.read?.invoke(document)
            if (numeric) {
                val revision = (own as? Number)?.toLong() ?: 0L
                if (revision > 0L) copy.writeLong(revision) else copy.writeNull()
            } else if (own is UUID && (own.mostSignificantBits != 0L || own.leastSignificantBits != 0L)) {
                copy.writeUuid(own)
            } else {
                copy.writeNull()
            }
        }
    }

    /**
     * The bulk insert committed: each document's settable version member gets what the call wrote for it, the Guid
     * version of [versions] or revision 1, as after a save. As in Marten the member is set for every document of the
     * call, so in a mode that may leave a stored row alone (ignore duplicates, a version that did not match) a
     * skipped document carries a version that is not the stored one.
     */
    fun committed(documents: List<Any>, versions: Array<UUID?>?) {
        val write = versionMember?.write ?: return
        if (!hasVersionColumn) return
        if (numeric) {
            val one: Any = if (mapping.revisionIsInt) 1 else 1L
            for (document in documents) write(document, one)
        } else if (versions != null) {
            for (i in documents.indices) write(documents[i], versions[i])
        }
    }

    override fun toString(): String = "DocumentBulkLoader(${mapping.documentType.name})"

    companion object {
        private const val TEMP_SUFFIX = "_temp"
        private const val UNIQUE_VIOLATION = "23505"

        /**
         * Marten's temporary table name, `<table>_temp`, cut so that it stays a name PostgreSQL does not truncate:
         * a table whose own name is 63 bytes would otherwise get a temporary table of the same name.
         */
        fun tempTableName(table: String): Identifier {
            val room = Identifier.MAX_BYTES - TEMP_SUFFIX.length
            var cut = table
            while (cut.toByteArray(StandardCharsets.UTF_8).size > room) {
                // a whole character at a time: never half of a surrogate pair
                cut = cut.substring(0, cut.length - if (cut.length > 1 && Character.isLowSurrogate(cut[cut.length - 1]) && Character.isHighSurrogate(cut[cut.length - 2])) 2 else 1)
            }
            return Identifier.of(cut + TEMP_SUFFIX)
        }
    }
}
