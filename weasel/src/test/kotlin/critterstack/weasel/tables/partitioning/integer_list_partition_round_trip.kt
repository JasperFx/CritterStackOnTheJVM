package critterstack.weasel.tables.partitioning

import critterstack.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/partitioning/integer_list_partition_round_trip.cs (weasel#320): declared integer list values
 * against PostgreSQL's read-back. no_delta_on_reapply_for_integer_list_values checks the partition half of the
 * delta through the #6 seam ([PartitionIntrospection.compare]). Schema `ip6_int_lists`.
 */
class integer_list_partition_round_trip {
    private val schema = "ip6_int_lists"
    private val theTable = Table("ip6_int_lists.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("age", "integer")
            .partitionByListValues()
            .addPartition("twenties", 20, 21, 22)
            .addPartition("thirties", 30, 31, 32)
    }

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    @Test
    fun no_delta_on_reapply_for_integer_list_values() {
        PartitionTesting.create(theTable)

        // Before weasel#320 the declared 20 never matched the read-back, and every migration rebuilt the table
        assertEquals(PartitionComparison.Kind.NONE, PartitionTesting.compare(theTable).kind)
    }

    @Test
    fun fetch_existing_matches_declared_integer_list_partitions() {
        PartitionTesting.create(theTable)

        val partitioning = PartitionTesting.fetchPartitioning(theTable) as ListPartitioning
        assertEquals("age", partitioning.columns.single())

        // Weasel's ListPartition("twenties", "20", "21", "22"): equality normalizes, an int 20 is the text 20
        assertTrue(partitioning.partitions.contains(ListPartition("twenties", "20", "21", "22")))
        assertTrue(partitioning.partitions.contains(ListPartition("thirties", 30, 31, 32)))
    }
}
