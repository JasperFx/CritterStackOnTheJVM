package critterstack.weasel.tables.indexes

import critterstack.weasel.SqlText
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.findDelta
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/Indexes/adding_an_index_to_an_existing_table.cs: an index added to a table that already exists is
 * built against rows, so [PostgresqlMigrator.buildIndexesConcurrentlyOnAlter] builds it concurrently; creating the
 * table builds it in place. Schema `ip6_adding_indexes`.
 */
class adding_an_index_to_an_existing_table {
    private val theTable = Table("idx_add_index.people").also {
        it.addColumn("id", "integer").asPrimaryKey()
        it.addColumn("first_name", "varchar")
        it.addColumn("last_name", "varchar")
        it.addColumn("user_name", "varchar")
    }

    /** The update a delta writes, with the user_name index added to a table that exists. */
    private fun updateSql(migrator: PostgresqlMigrator): String {
        val schema = "ip6_adding_indexes"
        val table = Table("ip6_adding_indexes.people").also {
            it.addColumn("id", "integer").asPrimaryKey()
            it.addColumn("user_name", "varchar")
        }
        return Db.connect().use { conn ->
            IndexDb.recreateSchema(conn, schema)
            try {
                Db.execOn(conn, table.toCreateSql())

                table.modifyColumn("user_name").addIndex()
                val delta = table.findDelta(conn)

                SqlText().also { delta.writeUpdate(migrator, it) }.toString()
            } finally {
                Db.execOn(conn, IndexDb.dropSchemaSql(schema))
            }
        }
    }

    @Test
    fun is_built_concurrently_when_the_migrator_asks_for_it() {
        val sql = updateSql(PostgresqlMigrator().also { it.buildIndexesConcurrentlyOnAlter = true })
        assertTrue(sql.contains("CREATE INDEX CONCURRENTLY"), sql)
    }

    @Test
    fun is_built_blocking_by_default() {
        val sql = updateSql(PostgresqlMigrator())
        assertTrue(sql.contains("CREATE INDEX"), sql)
        assertFalse(sql.contains("CONCURRENTLY"), sql)
    }

    @Test
    fun creating_the_table_is_left_blocking() {
        theTable.modifyColumn("user_name").addIndex()

        assertFalse(theTable.toCreateSql(PostgresqlMigrator().also { it.buildIndexesConcurrentlyOnAlter = true }).contains("CONCURRENTLY"))
    }
}
