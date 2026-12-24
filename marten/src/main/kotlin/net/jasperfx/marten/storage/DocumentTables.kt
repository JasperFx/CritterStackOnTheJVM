package net.jasperfx.marten.storage

import net.jasperfx.events.StorageConstants
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.DeleteStyle
import net.jasperfx.marten.DocumentMapping
import net.jasperfx.marten.MetadataColumn
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.PostgresqlIdentifier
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
 * | `mt_last_modified` | `timestamp with time zone`, default `transaction_timestamp()` | unless switched off |
 * | `mt_version` | `uuid`, not null, a random default | the Guid version; not with numeric revisions, and unless switched off |
 * | `mt_dotnet_type` | `varchar` | the JVM class name here; unless switched off |
 * | `mt_created_at` | `timestamp with time zone`, default `transaction_timestamp()` | opt-in (#37) |
 * | `correlation_id`, `causation_id`, `last_modified_by` | `varchar` | opt-in, each on its own (#37) |
 * | `headers` | `jsonb` | opt-in (#37) |
 * | `mt_version` | `bigint` or `integer`, not null, default 0 | numeric revisions only; Marten puts it after the columns above. `integer` when the revision is held in an `int` member (Marten's `IRevisioned`, marten#4614), `bigint` otherwise |
 * | `mt_doc_type` | `varchar`, default `'BASE'` | a document hierarchy only, with the index `mt_doc_<alias>_idx_mt_doc_type` (#37) |
 * | `mt_deleted` | `boolean`, default `FALSE` | a soft-deleted type only, with the index `mt_doc_<alias>_idx_mt_deleted` (#37) |
 * | `mt_deleted_at` | `timestamp with time zone` | a soft-deleted type only; `softDeletedWithIndex()` adds `mt_doc_<alias>_idx_mt_deleted_at`, over the deleted rows |
 *
 * The order is Marten's (`DocumentTable`). The key is named `pkey_mt_doc_<alias>_<columns>`, which is weasel's default.
 */
internal object DocumentTables {
    const val ID = "id"
    const val DATA = "data"
    const val TENANT_ID = "tenant_id"
    const val LAST_MODIFIED = "mt_last_modified"
    const val VERSION = "mt_version"
    const val DOTNET_TYPE = "mt_dotnet_type"
    const val CREATED_AT = "mt_created_at"
    const val CORRELATION_ID = "correlation_id"
    const val CAUSATION_ID = "causation_id"
    const val LAST_MODIFIED_BY = "last_modified_by"
    const val HEADERS = "headers"
    const val DOCUMENT_TYPE = "mt_doc_type"
    const val DELETED = "mt_deleted"
    const val DELETED_AT = "mt_deleted_at"

    fun tableFor(mapping: DocumentMapping<*>): Table {
        val table = Table(mapping.tableName)
        if (mapping.tenancyStyle == TenancyStyle.CONJOINED) {
            table.addColumn(TENANT_ID, "varchar").defaultValueByString(StorageConstants.DEFAULT_TENANT_ID).asPrimaryKey()
        }
        table.addColumn(ID, mapping.identity.columnType.sqlType).asPrimaryKey()
        table.addColumn(DATA, "jsonb").notNull()
        if (mapping.hasMetadata(MetadataColumn.LAST_MODIFIED)) {
            table.addColumn(LAST_MODIFIED, "timestamp with time zone").defaultValueByExpression("(transaction_timestamp())")
        }
        if (!mapping.useNumericRevisions && mapping.hasMetadata(MetadataColumn.VERSION)) {
            table.addColumn(VERSION, "uuid").notNull().defaultValueByExpression("(md5(random()::text || clock_timestamp()::text)::uuid)")
        }
        if (mapping.hasMetadata(MetadataColumn.DOTNET_TYPE)) table.addColumn(DOTNET_TYPE, "varchar").allowNulls()
        if (mapping.hasMetadata(MetadataColumn.CREATED_AT)) {
            table.addColumn(CREATED_AT, "timestamp with time zone").defaultValueByExpression("(transaction_timestamp())")
        }
        if (mapping.hasMetadata(MetadataColumn.CORRELATION_ID)) table.addColumn(CORRELATION_ID, "varchar").allowNulls()
        if (mapping.hasMetadata(MetadataColumn.CAUSATION_ID)) table.addColumn(CAUSATION_ID, "varchar").allowNulls()
        if (mapping.hasMetadata(MetadataColumn.LAST_MODIFIED_BY)) table.addColumn(LAST_MODIFIED_BY, "varchar").allowNulls()
        if (mapping.hasMetadata(MetadataColumn.HEADERS)) table.addColumn(HEADERS, "jsonb").allowNulls()
        if (mapping.useNumericRevisions) {
            if (mapping.revisionIsInt) table.addColumn(VERSION, "integer").notNull().defaultValue(0)
            else table.addColumn(VERSION, "bigint").notNull().defaultValue(0L)
        }
        if (mapping.isHierarchy) {
            table.addIndex(indexName(mapping, DOCUMENT_TYPE), DOCUMENT_TYPE)
            table.addColumn(DOCUMENT_TYPE, "varchar").defaultValueByString(DocumentMapping.BASE_ALIAS)
        }
        if (mapping.deleteStyle == DeleteStyle.SOFT_DELETE) {
            table.addColumn(DELETED, "boolean").defaultValueByExpression("FALSE")
            table.addIndex(indexName(mapping, DELETED), DELETED)
            table.addColumn(DELETED_AT, "timestamp with time zone").allowNulls()
            // Marten's AddDeletedAtIndex: the deleted rows by when they were deleted
            if (mapping.deletedAtIndexed) table.addIndex(indexName(mapping, DELETED_AT), DELETED_AT).predicate = DELETED
        }
        return table
    }

    /** Marten's `DocumentIndex` name: `<table>_idx_<column>`. */
    private fun indexName(mapping: DocumentMapping<*>, column: String): String =
        PostgresqlIdentifier.shorten(mapping.tableName.name.value + "_idx_" + column)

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
