package critterstack.weasel.tables.partitioning

import critterstack.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's table_partitioning, every test. detect_happy_path_difference_with_partitions checks the partition half
 * of the delta through the #6 seam ([PartitionIntrospection.compare]).
 */
class table_partitioning {
    private val schema = "part_table"

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    private fun existsInDatabase(table: Table) = PartitionTesting.tableExists(schema, table.identifier.name.value)

    @Test
    fun partition_strategy_is_none_by_default() {
        assertNull(Table("part_table.people").partitioning)
    }

    @Test
    fun build_create_statement_with_partitions_by_column_expression() {
        val table = Table("part_table.people")
        table.addColumn("id", "integer").asPrimaryKey().partitionByRange()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")

        assertTrue(table.toBasicCreateTableSql().contains("PARTITION BY RANGE (id)"))

        PartitionTesting.create(table)
        assertTrue(existsInDatabase(table))
    }

    @Test
    fun force_columns_in_range_partitions_to_be_primary_key() {
        val table = Table("part_table.people")
        table.addColumn("id", "integer").asPrimaryKey().partitionByRange()
        table.addColumn("modified", "timestamp").defaultValueByExpression("now()")
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")

        assertEquals(listOf("id"), assertInstanceOf(RangePartitioning::class.java, table.partitioning).columns)

        PartitionTesting.create(table)
        assertTrue(existsInDatabase(table))
    }

    @Test
    fun build_create_statement_with_partitions_by_range_expression() {
        val table = Table("part_table.people")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")

        table.partitionByRange("id")

        assertEquals(listOf("id"), assertInstanceOf(RangePartitioning::class.java, table.partitioning).columns)
        assertTrue(table.toBasicCreateTableSql().contains("PARTITION BY RANGE (id)"))

        PartitionTesting.create(table)
        assertTrue(existsInDatabase(table))
    }

    @Test
    fun detect_happy_path_difference_with_partitions() {
        val table = Table("part_table.people")
        table.addColumn("id", "integer").asPrimaryKey().partitionByRange()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")

        PartitionTesting.create(table)

        table.partitionByRange("id")

        assertEquals(PartitionComparison.Kind.NONE, PartitionTesting.compare(table).kind)
    }

    @Test
    fun fetch_existing_table_with_range_partition() {
        val table = Table("part_table.people")
        table.addColumn("id", "integer").asPrimaryKey().partitionByRange()
        table.addColumn("first_name", "varchar")
        table.addColumn("last_name", "varchar")
        table.addColumn("last_modified", "timestamp")

        PartitionTesting.create(table)

        val existing = PartitionTesting.fetchPartitioning(table)

        // Weasel asserts on the expected table here; the read-back is the point
        assertEquals(listOf("id"), (existing as RangePartitioning).columns)
        assertEquals(listOf("id"), (table.partitioning as RangePartitioning).columns)
    }
}
