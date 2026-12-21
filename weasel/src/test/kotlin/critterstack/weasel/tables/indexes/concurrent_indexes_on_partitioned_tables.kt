package critterstack.weasel.tables.indexes

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/partitioning/concurrent_indexes_on_partitioned_tables.cs, its one test of an unpartitioned table,
 * creation half: an index marked concurrent stays a plain `CREATE INDEX CONCURRENTLY` in the table's DDL, and the
 * script runs. The migration-convergence half, and the partitioned tests (which build through the migrator), are
 * issue #6 and the partitioning port; the three-step partitioned build itself is run by
 * IndexDdlExecutionTests.a_concurrent_index_on_a_partitioned_table_is_built_in_three_steps.
 */
class concurrent_indexes_on_partitioned_tables {
    private val schema = "idx_concurrent_partition_indexes"

    @BeforeEach
    fun createSchema() = Db.connect().use { IndexDb.recreateSchema(it, schema) }

    @AfterEach
    fun dropSchema() { Db.exec(IndexDb.dropSchemaSql(schema)) }

    /** Partial: the DDL and its creation. `SchemaMigration.DetermineAsync(...).Difference == None` is issue #6. */
    @Test
    fun an_unpartitioned_table_still_gets_a_plain_concurrent_index() {
        val table = Table(DbObjectName(schema, "plain"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("body", "varchar")
        table.indexes.add(IndexDefinition("idx_plain_body").againstColumns("body").also { it.isConcurrent = true })

        val ddl = table.toCreateSql()
        assertTrue(ddl.contains("CONCURRENTLY"), ddl)
        assertFalse(ddl.contains("ATTACH PARTITION"), ddl)

        IndexDb.runScript(ddl)
        Db.connect().use { assertTrue(IndexDb.indexExists(it, schema, "plain", "idx_plain_body")) }
    }
}
