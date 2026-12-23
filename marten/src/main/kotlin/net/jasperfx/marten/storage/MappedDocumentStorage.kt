package net.jasperfx.marten.storage

import net.jasperfx.events.SequentialGuid
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentMapping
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

/**
 * [DocumentStorage] for a mapped type (#34): Marten's closed-shape document storage, for the lightweight and
 * identity-map styles, with load by id and the upsert. It holds the statements of its table, written once from the
 * mapping, and the store's serializer.
 *
 * The upsert is Marten 10's own statement (`DocumentStorageDescriptorBuilder.BuildUpsertSql`), not a function call:
 * - **Guid version** (the default): `insert … on conflict (<key>) do update set data, mt_version, mt_dotnet_type,
 *   mt_last_modified`. Every write puts a new version; nothing is checked.
 * - **Numeric revisions**: a revision of 0 means "the next one" (1 for a new row, the stored one plus one otherwise).
 *   A given revision is written as it is, and only over a lower stored one: `where ? = 0 or mt_version < ?`. A write
 *   the guard refuses changes no row, and fails the save with a [ConcurrencyException].
 * - **Conjoined tenancy**: `tenant_id` is the first column and the first part of the conflict target.
 *
 * The insert and the update (#36) are Marten 10's too (`BuildInsertSql`, `BuildUpdateSql`), with the same columns:
 * - **Insert**: `insert … on conflict (<key>) do nothing`. A row that was not inserted fails the save with a
 *   [DocumentAlreadyExistsException], and the stored document is untouched.
 * - **Update**: `update … set … where id = ?`. A row that was not there fails the save with a
 *   [NonExistentDocumentException]. On numeric revisions it writes the next revision.
 * - **Delete**: `delete … where id = ?`, Marten's hard delete. An id that is not stored is not an error.
 *
 * `mt_last_modified` is the server's `transaction_timestamp()`, as in Marten. `mt_dotnet_type` holds the JVM class
 * name. No statement returns rows: the affected-row count says what happened, so a save's composite reads nothing.
 */
internal class MappedDocumentStorage<T : Any>(val mapping: DocumentMapping<T>, private val serializer: StoreSerializer) : DocumentStorage<T> {
    private val identity = mapping.identity
    private val conjoined = mapping.tenancyStyle == TenancyStyle.CONJOINED
    private val numeric = mapping.useNumericRevisions
    private val typeName: String = mapping.documentType.name

    private val loadSql: String = select(many = false)
    private val loadManySql: String = select(many = true)
    private val upsertSql: String = buildUpsert()
    private val insertSql: String = buildInsert()
    private val updateSql: String = buildUpdate()
    private val deleteSql: String = byId(SqlText().append("delete from ")).toString()
    private val existsSql: String = byId(SqlText().append("select exists(select 1 from ")).append(")").toString()

    override val documentType: Class<T> get() = mapping.documentType
    override val featureType: Class<*> get() = mapping.documentType

    override fun identity(document: T): Any = identity.idOf(document)

    override fun assignIdentity(document: T): Any = identity.assignIfEmpty(document, SequentialGuid::nextPostgresOrder)

    override fun requireIdentity(document: T): Any = identity.required(document)

    override fun identityKey(id: Any): Any = identity.keyOf(id)

    private fun select(many: Boolean): String {
        val sql = SqlText().append("select d.data from ").appendIdentifier(mapping.tableName).append(" as d where ")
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

    private fun buildUpsert(): String {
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
            sql.append("mt_version = CASE WHEN ? = 0 THEN d.mt_version + 1 ELSE ? END where ? = 0 or d.mt_version < ?")
        } else {
            sql.append("\"mt_version\" = excluded.\"mt_version\"")
        }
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

    /** Marten's `BuildUpdateSql`, without its `returning`: the affected-row count says whether the row was there. */
    private fun buildUpdate(): String {
        val sql = SqlText().append("update ").appendIdentifier(mapping.tableName)
            .append(" as d set data = ?::jsonb, \"mt_dotnet_type\" = ?, \"mt_last_modified\" = transaction_timestamp(), ")
        if (numeric) sql.append("mt_version = d.mt_version + 1") else sql.append("\"mt_version\" = ?")
        sql.append(" where d.id = ?")
        if (conjoined) sql.append(" and d.tenant_id = ?")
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

    override fun loadHandler(id: Any, tenantId: String): QueryHandler<T> {
        val value = identity.columnValue(id)
        return object : QueryHandler<T> {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(loadSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
                bindId(builder, value)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun handle(rs: ResultSet, index: Int): T? = if (rs.next()) serializer.fromJson(rs.getString(1), documentType) else null
        }
    }

    override fun loadManyHandler(ids: Collection<Any>, tenantId: String): QueryHandler<List<T>> {
        val values: Array<String?> = arrayOfNulls(ids.size)
        var i = 0
        for (id in ids) values[i++] = identity.columnValue(id).toString()
        return object : QueryHandler<List<T>> {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(loadManySql) // sql-gate: text written once by SqlText from the mapping's table name and literals
                builder.bindObject(values)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun handle(rs: ResultSet, index: Int): List<T> {
                val documents = ArrayList<T>(values.size)
                while (rs.next()) documents.add(serializer.fromJson(rs.getString(1), documentType))
                return documents
            }
        }
    }

    override fun upsert(document: T, tenantId: String): StorageOperation = upsert(document, tenantId, 0L)

    override fun upsert(document: T, tenantId: String, revision: Long): StorageOperation {
        require(revision >= 0) { "A revision is 0 (the next one) or positive, not $revision" }
        require(numeric || revision == 0L) { "$typeName is not stored with numeric revisions, so it cannot be written at revision $revision" }
        return Upsert(document, tenantId, revision)
    }

    override fun insert(document: T, tenantId: String): StorageOperation = Insert(document, tenantId)

    override fun update(document: T, tenantId: String): StorageOperation = Update(document, tenantId)

    override fun delete(id: Any, tenantId: String): StorageOperation {
        val value = identity.columnValue(id)
        return object : StorageOperation {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(deleteSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
                bindId(builder, value)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = sem.table == mapping.tableName.name.value
        }
    }

    override fun existsHandler(id: Any, tenantId: String): QueryHandler<Boolean> {
        val value = identity.columnValue(id)
        return object : QueryHandler<Boolean> {
            override fun configureCommand(builder: CommandBuilder) {
                builder.appendTemplate(existsSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
                bindId(builder, value)
                if (conjoined) builder.bindString(tenantId)
            }

            override fun handle(rs: ResultSet, index: Int): Boolean = rs.next() && rs.getBoolean(1)
        }
    }

    /** What the insert and the update share: the document, read when the command is written, and what an error names. */
    private abstract inner class Write(protected val document: T, protected val tenantId: String) : StorageOperation {
        protected val version: UUID? = if (numeric) null else UUID.randomUUID()

        override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = sem.table == mapping.tableName.name.value

        override fun identifies(sem: ServerErrorMessage): Boolean =
            sem.detail?.contains(identity.columnValue(identity.idOf(document)).toString()) == true
    }

    /** Marten's `InsertOperation`. */
    private inner class Insert(document: T, tenantId: String) : Write(document, tenantId) {
        override fun configureCommand(builder: CommandBuilder) {
            builder.appendTemplate(insertSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
            if (conjoined) builder.bindString(tenantId)
            bindId(builder, identity.columnValue(identity.idOf(document)))
            builder.bindString(serializer.toJson(document))
            builder.bindString(typeName)
            if (!numeric) builder.bindUuid(version)
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (result.updateCount == 0L) failures.add(DocumentAlreadyExistsException(documentType, identity.idOf(document)))
        }
    }

    /** Marten's `UpdateOperation`. */
    private inner class Update(document: T, tenantId: String) : Write(document, tenantId) {
        override fun configureCommand(builder: CommandBuilder) {
            builder.appendTemplate(updateSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
            builder.bindString(serializer.toJson(document))
            builder.bindString(typeName)
            if (!numeric) builder.bindUuid(version)
            bindId(builder, identity.columnValue(identity.idOf(document)))
            if (conjoined) builder.bindString(tenantId)
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (result.updateCount == 0L) failures.add(NonExistentDocumentException(documentType, identity.idOf(document)))
        }
    }

    /** Marten's `UpsertOperation`: one statement, one row. The version of a Guid-versioned write is made here, once. */
    private inner class Upsert(private val document: T, private val tenantId: String, private val revision: Long) : StorageOperation {
        private val version: UUID? = if (numeric) null else UUID.randomUUID()

        override fun configureCommand(builder: CommandBuilder) {
            // read when the command is written, so the document goes as it is at the save
            val id = identity.idOf(document)
            builder.appendTemplate(upsertSql) // sql-gate: text written once by SqlText from the mapping's table name and literals
            if (conjoined) builder.bindString(tenantId)
            bindId(builder, identity.columnValue(id))
            builder.bindString(serializer.toJson(document))
            builder.bindString(typeName)
            if (numeric) repeat(6) { builder.bindLong(revision) } else builder.bindUuid(version)
        }

        override fun postprocess(result: StatementResult, failures: MutableList<Throwable>) {
            if (result.updateCount == 1L) return
            val id = identity.idOf(document)
            if (numeric && result.updateCount == 0L) {
                failures.add(ConcurrencyException(
                    "Optimistic concurrency check failed for $typeName #$id: revision $revision is not above the stored revision"))
            } else {
                failures.add(CommandException("The upsert into ${mapping.tableName.qualifiedName} of #$id affected ${result.updateCount} rows", null))
            }
        }

        override fun couldHaveRaised(sem: ServerErrorMessage): Boolean = sem.table == mapping.tableName.name.value

        override fun identifies(sem: ServerErrorMessage): Boolean =
            sem.detail?.contains(identity.columnValue(identity.idOf(document)).toString()) == true
    }
}
