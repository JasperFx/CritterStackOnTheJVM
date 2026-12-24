package net.jasperfx.marten.storage

import net.jasperfx.events.SequentialGuid
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.InvalidDocumentException
import net.jasperfx.marten.NonExistentDocumentException
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.ConcurrencyException
import net.jasperfx.weasel.DocumentAlreadyExistsException
import net.jasperfx.weasel.QueryHandler
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.StatementResult
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.CommandException
import net.jasperfx.weasel.migrations.FeatureSchemaBase
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaObject
import org.postgresql.util.ServerErrorMessage
import java.sql.ResultSet
import java.util.UUID

/**
 * The schema objects of one document type: Marten's `DocumentSchema`. One table and nothing else: Marten 10 has no
 * per-document functions (marten#4404 removed `mt_upsert_`, `mt_insert_`, `mt_update_` and `mt_overwrite_`), and a
 * schema Marten 10 created holds none. Keyed by the document type, as Marten keys it.
 */
internal class DocumentFeature(val mapping: DocumentMapping<*>, migrator: Migrator) : FeatureSchemaBase(mapping.alias, migrator) {
    val table = DocumentTables.tableFor(mapping)

    override val storageType: Class<*> get() = mapping.documentType

    override fun schemaObjects(): Iterable<SchemaObject> = listOf(table)

    /** Marten's `DocumentSchema.DependentTypes`: the `mt_immutable_*` helpers come first. */
    override fun dependentTypes(): List<Class<*>> = listOf(SystemFunctionsFeature::class.java)
}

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
 * - **Overwrite**: the upsert without its guard, for a session opened with its concurrency checks off.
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
 * name.
 */
internal class MappedDocumentStorage<T : Any>(val mapping: DocumentMapping<T>, private val serializer: StoreSerializer) : DocumentStorage<T> {
    private val identity = mapping.identity
    private val conjoined = mapping.tenancyStyle == TenancyStyle.CONJOINED
    private val mode: ConcurrencyMode = when {
        mapping.useNumericRevisions -> ConcurrencyMode.NUMERIC
        mapping.useOptimisticConcurrency -> ConcurrencyMode.OPTIMISTIC
        else -> ConcurrencyMode.OFF
    }
    private val numeric = mode == ConcurrencyMode.NUMERIC
    private val optimistic = mode == ConcurrencyMode.OPTIMISTIC
    private val typeName: String = mapping.documentType.name

    private val versionMember: DocumentMember? = mapping.version

    /** The JSON name of a version member the store cannot set: a load puts the column's value there first. */
    private val versionJsonName: String? = versionMember?.takeIf { !it.isSettable }?.let { member ->
        serializer.jsonNames(mapping.documentType)[member.name] ?: throw InvalidDocumentException(
            "$typeName.${member.name} holds the version, and the store can neither set it (it is read-only) nor supply it through " +
                "the constructor (it is not part of the stored JSON). Make it settable, or let it be serialized")
    }

    /** True when a load reads `mt_version` beside the document. */
    private val selectsVersion = optimistic || versionMember != null

    /** True when a numeric write returns the revision it stored, to put it onto the document. */
    private val returnsRevision = numeric && versionMember?.isSettable == true

    private val loadSql: String = select(many = false)
    private val loadManySql: String = select(many = true)
    private val upsertSql: String = buildUpsert(guarded = true)
    private val overwriteSql: String = if (mode == ConcurrencyMode.OFF) upsertSql else buildUpsert(guarded = false)
    private val insertSql: String = buildInsert()
    private val updateSql: String = buildUpdate(guarded = true)
    private val unguardedUpdateSql: String = if (optimistic) buildUpdate(guarded = false) else updateSql
    private val deleteSql: String = byId(SqlText().append("delete from ")).toString()
    private val existsSql: String = byId(SqlText().append("select exists(select 1 from ")).append(")").toString()

    override val documentType: Class<T> get() = mapping.documentType
    override val featureType: Class<*> get() = mapping.documentType

    override fun identity(document: T): Any = identity.idOf(document)

    override fun assignIdentity(document: T): Any = identity.assignIfEmpty(document, SequentialGuid::nextPostgresOrder)

    override fun requireIdentity(document: T): Any = identity.required(document)

    override fun identityKey(id: Any): Any = identity.keyOf(id)

    private fun select(many: Boolean): String {
        val sql = SqlText().append("select d.data")
        if (selectsVersion) sql.append(", d.mt_version")
        sql.append(" from ").appendIdentifier(mapping.tableName).append(" as d where ")
        if (!many) {
            sql.append("d.id = ?")
        } else {
            when (identity.columnType) {
                IdColumnType.UUID -> sql.append("d.id = any(?::uuid[])")
                IdColumnType.STRING -> sql.append("d.id = any(?::varchar[])")
                IdColumnType.DATE -> sql.append("d.id = any(?::date[])")
            }
        }
        if (conjoined) sql.append(" and d.tenant_id = ?")
        return sql.toString()
    }

    /** Marten's `BuildUpsertSql`, and its `BuildOverwriteSql` when not [guarded]. */
    private fun buildUpsert(guarded: Boolean): String {
        val sql = SqlText().append("insert into ").appendIdentifier(mapping.tableName).append(" as d (")
        if (conjoined) sql.append("tenant_id, ")
        sql.append("id, data, \"mt_dotnet_type\", \"mt_last_modified\", \"mt_version\") values (")
        if (conjoined) sql.append("?, ")
        sql.append("?, ?::jsonb, ?, transaction_timestamp(), ")
        if (numeric) sql.append("CASE WHEN ? = 0 THEN 1 ELSE ? END") else sql.append("?")
        if (conjoined) sql.append(") on conflict (tenant_id, id)") else sql.append(") on conflict (id)")
        sql.append(" do update set data = excluded.data, \"mt_dotnet_type\" = excluded.\"mt_dotnet_type\", ")
            .append("\"mt_last_modified\" = excluded.\"mt_last_modified\", ")
        if (numeric) {
            sql.append("mt_version = CASE WHEN ? = 0 THEN d.mt_version + 1 ELSE ? END")
            if (guarded) sql.append(" where ? = 0 or d.mt_version < ?")
        } else {
            sql.append("\"mt_version\" = excluded.\"mt_version\"")
            if (guarded && optimistic) sql.append(" where d.mt_version = ?")
        }
        if (returnsRevision) sql.append(" returning mt_version")
        return sql.toString()
    }

    /** Marten's `BuildInsertSql`, without its `returning`: the affected-row count says whether the row went in. */
    private fun buildInsert(): String {
        val sql = SqlText().append("insert into ").appendIdentifier(mapping.tableName).append(" as d (")
        if (conjoined) sql.append("tenant_id, ")
        sql.append("id, data, \"mt_dotnet_type\", \"mt_last_modified\", \"mt_version\") values (")
        if (conjoined) sql.append("?, ")
        sql.append("?, ?::jsonb, ?, transaction_timestamp(), ")
        // a numeric revision starts at 1, as the upsert's does for a new row
        if (numeric) sql.append("1") else sql.append("?")
        if (conjoined) sql.append(") on conflict (tenant_id, id) do nothing") else sql.append(") on conflict (id) do nothing")
        return sql.toString()
    }

    /**
     * Marten's `BuildUpdateSql`: the affected-row count says whether the row was there and, when [guarded], whether
     * it still held the expected Guid version. A numeric update writes the next revision, which nothing can refuse.
     */
    private fun buildUpdate(guarded: Boolean): String {
        val sql = SqlText().append("update ").appendIdentifier(mapping.tableName)
            .append(" as d set data = ?::jsonb, \"mt_dotnet_type\" = ?, \"mt_last_modified\" = transaction_timestamp(), ")
        if (numeric) sql.append("mt_version = d.mt_version + 1") else sql.append("\"mt_version\" = ?")
        sql.append(" where d.id = ?")
        if (conjoined) sql.append(" and d.tenant_id = ?")
        if (guarded && optimistic) sql.append(" and d.mt_version = ?")
        if (returnsRevision) sql.append(" returning mt_version")
        return sql.toString()
    }

    /** Adds the table and the `where` that finds one row by its id (and its tenant) to a statement's opening words. */
    private fun byId(sql: SqlText): SqlText {
        sql.appendIdentifier(mapping.tableName).append(" as d where d.id = ?")
        if (conjoined) sql.append(" and d.tenant_id = ?")
        return sql
    }

    private fun bindId(builder: CommandBuilder, value: Any) {
        when (value) {
            is UUID -> builder.bindUuid(value)
            is String -> builder.bindString(value)
            else -> builder.bindObject(value) // a LocalDate, which the driver sends as a date
        }
    }

    /**
     * The document of the row [rs] is on. With a version read beside it: the version member gets the stored value,
     * and the session learns the Guid version it will expect at the next write. [knownId] is the id that was asked
     * for, when one was.
     */
    private fun read(rs: ResultSet, session: StorageSession, knownId: Any?): T {
        val json = rs.getString(1)
        if (!selectsVersion) return serializer.fromJson(json, documentType)
        val stored: Any? = when {
            !numeric -> rs.getObject(2, UUID::class.java)
            mapping.revisionIsInt -> rs.getInt(2)
            else -> rs.getLong(2)
        }
        val document = if (versionJsonName != null) {
            serializer.fromJson(json, documentType, versionJsonName, stored)
        } else {
            serializer.fromJson(json, documentType).also { versionMember?.write?.invoke(it, stored) }
        }
        if (optimistic && stored != null) session.versions.store(documentType, knownId ?: identity.idOf(document), stored as UUID)
        return document
    }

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
        val guarded = optimistic && session.checksConcurrency
        val expected = if (guarded) expectedVersion(document, identity.idOf(document), session) else null
        return Update(document, session, if (guarded) updateSql else unguardedUpdateSql, guarded, expected)
    }

    override fun delete(id: Any, session: StorageSession): StorageOperation {
        val value = identity.columnValue(id)
        val tenantId = session.tenantId
        return object : StorageOperation {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(deleteSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
                bindId(builder, value)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = sem.table == mapping.tableName.name.value
        }
    }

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
        protected val version: UUID? = if (numeric) null else UUID.randomUUID()

        /** What the statement did, kept for [committed]: nothing, the Guid version went in, or the revision that did. */
        private var outcome: Long = NOTHING

        override val returnsRows: Boolean get() = returnsRevision

        override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = sem.table == mapping.tableName.name.value

        override fun identifies(sem: ServerErrorMessage): Boolean =
            sem.detail?.contains(identity.columnValue(identity.idOf(document)).toString()) == true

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
                val write = versionMember?.write ?: return
                if (mapping.revisionIsInt) write(document, landed.toInt()) else write(document, landed)
            }
        }
    }

    /** Marten's `InsertOperation`. */
    private inner class Insert(document: T, session: StorageSession) : Write(document, session) {
        override val returnsRows: Boolean get() = false

        override fun configureCommand(builder: CommandBuilder) {
            builder.appendTemplate(insertSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
            if (conjoined) builder.bindString(tenantId)
            bindId(builder, identity.columnValue(identity.idOf(document)))
            builder.bindString(serializer.toJson(document))
            builder.bindString(typeName)
            if (!numeric) builder.bindUuid(version)
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (result.updateCount == 0L) {
                wroteNothing()
                failures.add(DocumentAlreadyExistsException(documentType, identity.idOf(document)))
            } else if (numeric) {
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
            builder.bindString(serializer.toJson(document))
            builder.bindString(typeName)
            if (!numeric) builder.bindUuid(version)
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
            builder.bindString(serializer.toJson(document))
            builder.bindString(typeName)
            if (numeric) {
                repeat(4) { builder.bindLong(revision) }
                if (guarded) repeat(2) { builder.bindLong(revision) }
            } else {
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
