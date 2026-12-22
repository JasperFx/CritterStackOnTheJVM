package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * Weasel's Tables/partitioning/hash_partition_ordering.cs: pg_inherits has no order, so the partitions of a
 * hash-partitioned table can come back in any. Weasel reorders its private list by reflection; here the read-back
 * path ([HashPartitioning.addReadPartition]) takes them in the catalog's order.
 */
class hash_partition_ordering {
    private fun asReadInOrder(vararg catalogOrder: String): HashPartitioning {
        val declared = HashPartitioning(listOf("last_name"), listOf("one", "two", "three"))
        return HashPartitioning(listOf("last_name")).also { read ->
            for (suffix in catalogOrder) read.addReadPartition(declared.partitions.single { it.suffix == suffix })
        }
    }

    @ParameterizedTest
    @CsvSource("one, two, three", "three, one, two", "two, three, one", "three, two, one")
    fun the_same_partitions_in_any_order_are_not_a_rebuild(first: String, second: String, third: String) {
        val expected = HashPartitioning(listOf("last_name"), listOf("one", "two", "three"))

        assertEquals(PartitionComparison.Kind.NONE, expected.createDelta(Table("partitions.people"), asReadInOrder(first, second, third)).kind)
    }

    @Test
    fun swapping_which_suffix_holds_which_remainder_is_still_a_rebuild() {
        val expected = HashPartitioning(listOf("last_name"), listOf("one", "two", "three"))
        val actual = HashPartitioning(listOf("last_name"), listOf("two", "one", "three"))

        assertEquals(PartitionComparison.Kind.REBUILD, expected.createDelta(Table("partitions.people"), actual).kind)
    }
}
