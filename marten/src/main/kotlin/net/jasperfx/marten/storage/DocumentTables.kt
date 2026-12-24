package net.jasperfx.marten.storage

import net.jasperfx.events.StorageConstants
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.tables.Table

/**
 * Marten's `DocumentTable`: the table of one document type, with Marten 10's names, column order and defaults, so a
 * .NET store can share it (#34, measured by the interop harness's schema parity).
 *
 * | Column | Type | |
 * |---|---|---|
 * | `tenant_id` | `varchar`, default `'*DEFAULT*'` | conjoined tenancy only; it leads the primary key |
 * | `id` | `uuid` or `varchar` | primary key |
 * | `data` | `jsonb`, not null | the document |
 * | `mt_last_modified` | `timestamp with time zone`, default `transaction_timestamp()` | |
 * | `mt_version` | `uuid`, not null, a random default | the Guid version; not with numeric revisions |
 * | `mt_dotnet_type` | `varchar` | the JVM class name here |
 * | `mt_version` | `bigint` or `integer`, not null, default 0 | numeric revisions only; Marten puts it after `mt_dotnet_type`. `integer` when the revision is held in an `int` member (Marten's `IRevisioned`, marten#4614), `bigint` otherwise |
 *
 * The key is named `pkey_mt_doc_<alias>_<columns>`, which is weasel's default.
 */
internal object DocumentTables {
    const val ID = "id"
    const val DATA = "data"
    const val TENANT_ID = "tenant_id"
    const val LAST_MODIFIED = "mt_last_modified"
    const val VERSION = "mt_version"
    const val DOTNET_TYPE = "mt_dotnet_type"

    fun tableFor(mapping: DocumentMapping<*>): Table {
        val table = Table(mapping.tableName)
        if (mapping.tenancyStyle == TenancyStyle.CONJOINED) {
            table.addColumn(TENANT_ID, "varchar").defaultValueByString(StorageConstants.DEFAULT_TENANT_ID).asPrimaryKey()
        }
        table.addColumn(ID, mapping.identity.columnType.sqlType).asPrimaryKey()
        table.addColumn(DATA, "jsonb").notNull()
        table.addColumn(LAST_MODIFIED, "timestamp with time zone").defaultValueByExpression("(transaction_timestamp())")
        if (!mapping.useNumericRevisions) {
            table.addColumn(VERSION, "uuid").notNull().defaultValueByExpression("(md5(random()::text || clock_timestamp()::text)::uuid)")
        }
        table.addColumn(DOTNET_TYPE, "varchar").allowNulls()
        if (mapping.useNumericRevisions) {
            if (mapping.revisionIsInt) table.addColumn(VERSION, "integer").notNull().defaultValue(0)
            else table.addColumn(VERSION, "bigint").notNull().defaultValue(0L)
        }
        return table
    }

    /**
     * A single-tenanted document with a Guid id and Marten 10's default metadata, for a table that has no document
     * type of its own (the dead letter events).
     */
    fun guidIdTable(identifier: DbObjectName): Table {
        val table = Table(identifier)
        table.addColumn(ID, "uuid").asPrimaryKey()
        table.addColumn(DATA, "jsonb").notNull()
        table.addColumn(LAST_MODIFIED, "timestamp with time zone").defaultValueByExpression("(transaction_timestamp())")
        table.addColumn(VERSION, "uuid").notNull().defaultValueByExpression("(md5(random()::text || clock_timestamp()::text)::uuid)")
        table.addColumn(DOTNET_TYPE, "varchar").allowNulls()
        return table
    }
}
