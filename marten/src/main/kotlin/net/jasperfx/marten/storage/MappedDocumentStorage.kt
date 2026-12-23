package net.jasperfx.marten.storage

import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.StoreSerializer
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.ConcurrencyException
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

    override val documentType: Class<T> get() = mapping.documentType
    override val featureType: Class<*> get() = mapping.documentType

    override fun identity(document: T): Any = identity.idOf(document)

    private fun select(many: Boolean): String {
        val sql = SqlText().append("select d.data from ").appendIdentifier(mapping.tableName).append(" as d where ")
        if (!many) {
            sql.append("d.id = ?")
        } else if (identity.columnType == IdColumnType.UUID) {
            sql.append("d.id = any(?::uuid[])")
        } else {
            sql.append("d.id = any(?::varchar[])")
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

    private fun bindId(builder: CommandBuilder, value: Any) {
        if (value is UUID) builder.bindUuid(value) else builder.bindString(value as String)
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
