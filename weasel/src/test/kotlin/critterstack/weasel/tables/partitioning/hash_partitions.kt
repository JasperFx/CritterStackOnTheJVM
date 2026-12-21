package critterstack.weasel.tables.partitioning

import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's hash_partitions. Not ported (issue #6): reattaching_a_partition_is_not_drift, fetch_the_existing_tables,
 * parse_expression (reading `FOR VALUES WITH (…)` back out of the catalog).
 */
class hash_partitions {
    private val schema = "part_hash"
    private val theTable = Table("part_hash.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("last_name", "varchar")
        addColumn("role", "varchar").partitionByHash("one", "two", "three")
    }

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    @Test
    fun get_partition_table_names() {
        assertEquals(listOf("people_one", "people_two", "people_three"), theTable.partitionTableNames())
    }

    @Test
    fun write_sql_for_partition_by_hash() {
        val sql = theTable.toCreateSql(PostgresqlMigrator())

        assertTrue(sql.contains("PARTITION BY HASH (role)"))
        assertTrue(sql.contains("create table if not exists part_hash.people_one partition of part_hash.people for values with (modulus 3, remainder 0);"))
        assertTrue(sql.contains("create table if not exists part_hash.people_two partition of part_hash.people for values with (modulus 3, remainder 1);"))
        assertTrue(sql.contains("create table if not exists part_hash.people_three partition of part_hash.people for values with (modulus 3, remainder 2);"))

        PartitionTesting.create(theTable)
        assertEquals(
            mapOf(
                "people_one" to "FOR VALUES WITH (modulus 3, remainder 0)",
                "people_three" to "FOR VALUES WITH (modulus 3, remainder 2)",
                "people_two" to "FOR VALUES WITH (modulus 3, remainder 1)",
            ),
            PartitionTesting.partitionsOf(theTable.identifier),
        )
    }
}
