package net.jasperfx.marten.storage

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.tables.Table

/**
 * Marten's `DocumentTable` for the one shape the store needs before document storage exists: a single-tenanted
 * document with a Guid id and Marten 10's default metadata (`mt_last_modified`, `mt_version`, `mt_dotnet_type`).
 */
internal object DocumentTables {
    fun guidIdTable(identifier: DbObjectName): Table {
        val table = Table(identifier)
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("data", "jsonb").notNull()
        table.addColumn("mt_last_modified", "timestamp with time zone").defaultValueByExpression("(transaction_timestamp())")
        table.addColumn("mt_version", "uuid").notNull().defaultValueByExpression("(md5(random()::text || clock_timestamp()::text)::uuid)")
        table.addColumn("mt_dotnet_type", "varchar").allowNulls()
        return table
    }
}
