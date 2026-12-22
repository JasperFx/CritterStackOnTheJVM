package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's partition_creation_is_idempotent: CREATE TABLE IF NOT EXISTS … PARTITION OF, so two concurrent schema
 * appliers that both compute the same missing partition do not fail with 42P07.
 */
class partition_creation_is_idempotent {
    private val schema = "part_idem"

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    private fun people() = Table("part_idem.people").apply { addColumn("id", "integer").asPrimaryKey() }

    @Test
    fun reapplying_list_partition_ddl_of_an_existing_partition_does_not_throw() {
        val table = people()
        table.addColumn("role", "varchar").partitionByListValues().addPartition("admin", "admin")
        PartitionTesting.create(table)

        // Re-issue the same partition DDL as a racing second applier would: must not throw 42P07
        Db.exec(PartitionTesting.ddl { ListPartition("admin", "admin").writeCreateStatement(it, table) })
    }

    @Test
    fun reapplying_range_partition_ddl_of_an_existing_partition_does_not_throw() {
        val table = people()
        table.addColumn("role", "varchar").partitionByRange().addRange("twenties", 20, 29)
        PartitionTesting.create(table)

        Db.exec(PartitionTesting.ddl { RangePartition("twenties", 20, 29).writeCreateStatement(it, table) })
    }

    @Test
    fun reapplying_hash_partition_ddl_of_an_existing_partition_does_not_throw() {
        val table = people()
        table.addColumn("role", "varchar").partitionByHash("one", "two", "three")
        PartitionTesting.create(table)

        Db.exec(PartitionTesting.ddl { HashPartition("one", 3, 0).writeCreateStatement(it, table) })
    }

    @Test
    fun reapplying_default_partition_ddl_of_an_existing_partition_does_not_throw() {
        val table = people()
        table.addColumn("role", "varchar").partitionByListValues().addPartition("admin", "admin")
        PartitionTesting.create(table)

        val ddl = PartitionTesting.ddl { writeDefaultPartition(it, table.identifier) }
        Db.exec(ddl) // the table already made people_default
        Db.exec(ddl) // a racing applier
    }
}
