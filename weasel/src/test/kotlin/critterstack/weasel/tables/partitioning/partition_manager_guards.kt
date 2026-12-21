package critterstack.weasel.tables.partitioning

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Weasel's partition_manager_guards (weasel#524): a manager owns the whole partition set, so a statically declared
 * partition beside one is refused, in either order. `InvalidOperationException` is [IllegalStateException] here.
 *
 * Not ported: a_null_manager_is_still_an_argument_null_exception (the parameter is non-null in Kotlin, so the
 * compiler refuses a null).
 */
class partition_manager_guards {
    private val stubListManager = ListPartitionManager { listOf(ListPartition("one", "one")) }
    private val stubRangeManager = RangePartitionManager { listOf(RangePartition("y2026", "2026-01-01", "2027-01-01")) }

    @Test
    fun list_manager_first_then_a_static_partition_is_refused() {
        val partitioning = ListPartitioning(listOf("tenant_id")).usePartitionManager(stubListManager)

        val e = assertThrows(IllegalStateException::class.java) { partitioning.addPartition("two", "two") }
        assertTrue(e.message!!.contains("owned by a partition manager"))
    }

    @Test
    fun list_static_partition_first_then_a_manager_is_refused() {
        val partitioning = ListPartitioning(listOf("tenant_id")).addPartition("two", "two")

        val e = assertThrows(IllegalStateException::class.java) { partitioning.usePartitionManager(stubListManager) }
        assertTrue(e.message!!.contains("two"))
    }

    @Test
    fun range_manager_first_then_a_static_range_is_refused() {
        val partitioning = RangePartitioning(listOf("occurred_at")).usePartitionManager(stubRangeManager)

        val e = assertThrows(IllegalStateException::class.java) { partitioning.addRange("y2027", "2027-01-01", "2028-01-01") }
        assertTrue(e.message!!.contains("owned by a partition manager"))
    }

    @Test
    fun range_static_range_first_then_a_manager_is_refused() {
        val partitioning = RangePartitioning(listOf("occurred_at")).addRange("y2027", "2027-01-01", "2028-01-01")

        val e = assertThrows(IllegalStateException::class.java) { partitioning.usePartitionManager(stubRangeManager) }
        assertTrue(e.message!!.contains("y2027"))
    }

    @Test
    fun a_manager_on_a_fresh_partitioning_is_fine() {
        assertDoesNotThrow { ListPartitioning(listOf("tenant_id")).usePartitionManager(stubListManager) }
        assertDoesNotThrow { RangePartitioning(listOf("occurred_at")).usePartitionManager(stubRangeManager) }
    }

    @Test
    fun several_static_partitions_without_a_manager_are_fine() {
        assertDoesNotThrow { ListPartitioning(listOf("tenant_id")).addPartition("one", "one").addPartition("two", "two") }
        assertDoesNotThrow {
            RangePartitioning(listOf("occurred_at"))
                .addRange("y2026", "2026-01-01", "2027-01-01")
                .addRange("y2027", "2027-01-01", "2028-01-01")
        }
    }

    @Test
    fun a_list_manager_still_clears_the_default_partition() {
        val partitioning = ListPartitioning(listOf("tenant_id"))
        assertTrue(partitioning.enableDefaultPartition, "the default starts enabled")

        partitioning.usePartitionManager(stubListManager)

        assertFalse(partitioning.enableDefaultPartition)
    }

    /** Weasel's `AddPartitionWithSqlLiterals`, the read-back path, takes the catalog's partitions whatever owns the set. */
    @Test
    fun the_internal_literal_overload_is_not_guarded() {
        val partitioning = ListPartitioning(listOf("tenant_id")).usePartitionManager(stubListManager)

        assertDoesNotThrow { partitioning.addPartitionWithSqlLiterals("read_back", "'x'") }
    }
}
