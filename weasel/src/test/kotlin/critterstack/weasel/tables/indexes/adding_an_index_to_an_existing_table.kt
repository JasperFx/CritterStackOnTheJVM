package critterstack.weasel.tables.indexes

import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/Indexes/adding_an_index_to_an_existing_table.cs, its one DDL test. The other two write a table
 * delta's update (issue #6). Weasel passes `PostgresqlMigrator { BuildIndexesConcurrentlyOnAlter = true }`; the
 * migrator here has no such option yet (it belongs with the deltas), so the default migrator is used: what is pinned
 * is that creating the table builds an ordinary index in place.
 */
class adding_an_index_to_an_existing_table {
    private val theTable = Table("idx_add_index.people").also {
        it.addColumn("id", "integer").asPrimaryKey()
        it.addColumn("first_name", "varchar")
        it.addColumn("last_name", "varchar")
        it.addColumn("user_name", "varchar")
    }

    @Test
    fun creating_the_table_is_left_blocking() {
        theTable.modifyColumn("user_name").addIndex()

        assertFalse(theTable.toCreateSql().contains("CONCURRENTLY"))
    }
}
