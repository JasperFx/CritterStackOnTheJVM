package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's hash_partitions, every test. reattaching_a_partition_is_not_drift checks the partition half of the delta
 * through the #6 seam ([PartitionIntrospection.compare]), not the whole table delta.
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

    @Test
    fun reattaching_a_partition_is_not_drift() {
        PartitionTesting.create(theTable)

        // Detach and reattach one partition: pg_inherits now returns it in another position
        net.jasperfx.weasel.testing.Db.exec(
            "alter table part_hash.people detach partition part_hash.people_two; " +
                "alter table part_hash.people attach partition part_hash.people_two for values with (modulus 3, remainder 1)",
        )

        assertEquals(PartitionComparison.Kind.NONE, PartitionTesting.compare(theTable).kind)
    }

    @Test
    fun fetch_the_existing_tables() {
        PartitionTesting.create(theTable)

        val partitioning = PartitionTesting.fetchPartitioning(theTable) as HashPartitioning
        assertEquals("role", partitioning.columns.single())

        assertEquals(3, partitioning.partitions.size)
        assertTrue(partitioning.partitions.contains(HashPartition("one", 3, 0)))
        assertTrue(partitioning.partitions.contains(HashPartition("two", 3, 1)))
        assertTrue(partitioning.partitions.contains(HashPartition("three", 3, 2)))
    }

    @Test
    fun parse_expression() {
        val partition = HashPartition.parse("suffix", "FOR VALUES WITH (modulus 3, remainder 0)")
        assertEquals(3, partition.modulus)
        assertEquals(0, partition.remainder)
        assertEquals("suffix", partition.suffix)
    }
}
