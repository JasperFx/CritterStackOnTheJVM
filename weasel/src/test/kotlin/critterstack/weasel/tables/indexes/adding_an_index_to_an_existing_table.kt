package critterstack.weasel.tables.indexes

import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.findDelta
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/Indexes/adding_an_index_to_an_existing_table.cs. creating_the_table_is_left_blocking pins that
 * creating the table builds an ordinary index in place. is_built_blocking_by_default writes the table delta's update,
 * so it waits for the table delta port. is_built_concurrently_when_the_migrator_asks_for_it needs Weasel's
 * `PostgresqlMigrator.BuildIndexesConcurrentlyOnAlter`, which the migrator here does not have (see the ledger); the
 * delta's index DDL for it is [critterstack.weasel.tables.IndexDefinition.buildCreateSql] with `concurrently = true`.
 */
class adding_an_index_to_an_existing_table {
    private val theTable = Table("idx_add_index.people").also {
        it.addColumn("id", "integer").asPrimaryKey()
        it.addColumn("first_name", "varchar")
        it.addColumn("last_name", "varchar")
        it.addColumn("user_name", "varchar")
    }

    @Test
    @Disabled("needs the table delta port: writes Table.createDelta's update")
    fun is_built_blocking_by_default() {
        val schema = "ip6_adding_indexes"
        val table = Table("ip6_adding_indexes.people").also {
            it.addColumn("id", "integer").asPrimaryKey()
            it.addColumn("user_name", "varchar")
        }
        Db.connect().use { conn ->
            IndexDb.recreateSchema(conn, schema)
            try {
                Db.execOn(conn, table.toCreateSql())

                table.modifyColumn("user_name").addIndex()
                val delta = table.findDelta(conn)

                val sql = SqlText().also { delta.writeUpdate(PostgresqlMigrator(), it) }.toString()
                assertTrue(sql.contains("CREATE INDEX"), sql)
                assertFalse(sql.contains("CONCURRENTLY"), sql)
            } finally {
                Db.execOn(conn, IndexDb.dropSchemaSql(schema))
            }
        }
    }

    @Test
    fun creating_the_table_is_left_blocking() {
        theTable.modifyColumn("user_name").addIndex()

        assertFalse(theTable.toCreateSql().contains("CONCURRENTLY"))
    }
}
