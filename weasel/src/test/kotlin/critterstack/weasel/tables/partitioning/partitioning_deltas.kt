package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Weasel's Tables/partitioning/partitioning_deltas.cs: `IPartitionStrategy.CreateDelta`, here
 * [TablePartitioning.createDelta] returning a [PartitionComparison] (Weasel's `PartitionDelta` None / Additive /
 * Rebuild is NONE / UPDATE / REBUILD, and `out missing` is [PartitionComparison.missing]).
 */
class partitioning_deltas {
    private val hash1: TablePartitioning = HashPartitioning(listOf("role"), listOf("one", "two", "three"))

    private val range1: TablePartitioning = RangePartitioning(listOf("roles"))
        .addRange("one", "a", "b")
        .addRange("two", "c", "d")

    private val list1: TablePartitioning = ListPartitioning(listOf("roles"))
        .addPartition("one", "one")
        .addPartition("two", "two")

    private val table get() = Table(DbObjectName("partitions", "people"))

    private val NONE = PartitionComparison.Kind.NONE
    private val UPDATE = PartitionComparison.Kind.UPDATE
    private val REBUILD = PartitionComparison.Kind.REBUILD

    @Test
    fun always_return_a_full_change_when_partioning_is_different() {
        assertEquals(REBUILD, hash1.createDelta(table, list1).kind)
        assertEquals(REBUILD, hash1.createDelta(table, range1).kind)
        assertEquals(REBUILD, list1.createDelta(table, range1).kind)
        assertEquals(REBUILD, list1.createDelta(table, hash1).kind)
        assertEquals(REBUILD, range1.createDelta(table, list1).kind)
        assertEquals(REBUILD, range1.createDelta(table, hash1).kind)
    }

    @Test
    fun hash_is_different_with_different_columns() {
        val hash2 = HashPartitioning(listOf("role", "other"), listOf("one", "two", "three"))

        assertEquals(REBUILD, hash2.createDelta(table, hash1).kind)
        assertEquals(REBUILD, hash1.createDelta(table, hash2).kind)
    }

    @Test
    fun hash_is_automatic_rebuild_if_anything_is_different() {
        val hash2 = HashPartitioning(listOf("role"), listOf("four", "two", "three"))
        val hash3 = HashPartitioning(listOf("role"), listOf("one", "two", "three", "four"))

        assertEquals(REBUILD, hash2.createDelta(table, hash1).kind)
        assertEquals(REBUILD, hash1.createDelta(table, hash2).kind)
        assertEquals(REBUILD, hash3.createDelta(table, hash2).kind)
        assertEquals(REBUILD, hash3.createDelta(table, hash1).kind)
        assertEquals(REBUILD, hash1.createDelta(table, hash2).kind)
        assertEquals(REBUILD, hash1.createDelta(table, hash3).kind)
    }

    @Test
    fun range_is_different_with_different_columns() {
        val range2 = RangePartitioning(listOf("roles", "other"))
            .addRange("one", "a", "b")
            .addRange("two", "c", "d")

        assertEquals(REBUILD, range2.createDelta(table, range1).kind)
        assertEquals(REBUILD, range1.createDelta(table, range2).kind)
    }

    @Test
    fun range_is_different_with_non_matching_partition_because_range_is_different() {
        val range2 = RangePartitioning(listOf("roles"))
            .addRange("one", "a", "b")
            .addRange("two", "f", "g")

        assertEquals(REBUILD, range2.createDelta(table, range1).kind)
        assertEquals(REBUILD, range1.createDelta(table, range2).kind)
    }

    @Test
    fun range_is_different_with_non_matching_partition_because_name_is_different() {
        val range2 = RangePartitioning(listOf("roles"))
            .addRange("one", "a", "b")
            .addRange("two_different", "c", "d")

        assertEquals(REBUILD, range2.createDelta(table, range1).kind)
        assertEquals(REBUILD, range1.createDelta(table, range2).kind)
    }

    @Test
    fun honor_table_saying_to_ignore_partitions() {
        val range2 = RangePartitioning(listOf("roles"))
            .addRange("one", "a", "b")
            .addRange("two", "c", "d")
            .addRange("three", "e", "f")

        val ignoring = table.also { it.ignorePartitionsInMigration = true }

        assertEquals(NONE, range2.createDelta(ignoring, range1).kind)
    }

    @Test
    fun range_is_additive_with_all_new_partitions() {
        val range2 = RangePartitioning(listOf("roles"))
            .addRange("one", "a", "b")
            .addRange("two", "c", "d")
            .addRange("three", "e", "f")

        val delta = range2.createDelta(table, range1)
        assertEquals(UPDATE, delta.kind)
        // Weasel compares with RangePartition("three", "'e'", "'f'"): its bounds were SQL literals
        assertEquals(RangePartition("three", "e", "f"), delta.missing.single())
    }

    @Test
    fun range_rebuild_if_partition_has_been_removed() {
        val range2 = RangePartitioning(listOf("roles"))
            .addRange("one", "a", "b")
            .addRange("two", "c", "d")
            .addRange("three", "e", "f")

        assertEquals(REBUILD, range1.createDelta(table, range2).kind)
    }

    @Test
    fun list_is_different_with_non_matching_partition_because_name_is_different() {
        val list2 = ListPartitioning(listOf("roles"))
            .addPartition("one", "one")
            .addPartition("different", "two")

        assertEquals(REBUILD, list2.createDelta(table, list1).kind)
        assertEquals(REBUILD, list1.createDelta(table, list2).kind)
    }

    @Test
    fun list_is_additive_with_all_new_partitions() {
        val list2 = ListPartitioning(listOf("roles"))
            .addPartition("one", "one")
            .addPartition("two", "two")
            .addPartition("three", "three")

        val delta = list2.createDelta(table, list1)
        assertEquals(UPDATE, delta.kind)
        assertEquals(ListPartition("three", "three"), delta.missing.single())
    }

    @Test
    fun list_honors_ignore_partitions_on_table() {
        val list2 = ListPartitioning(listOf("roles"))
            .addPartition("one", "one")
            .addPartition("two", "two")
            .addPartition("three", "three")

        val ignoring = table.also { it.ignorePartitionsInMigration = true }

        assertEquals(NONE, list2.createDelta(ignoring, list1).kind)
    }

    @Test
    fun list_rebuild_if_partition_has_been_removed() {
        val list2 = ListPartitioning(listOf("roles"))
            .addPartition("one", "one")
            .addPartition("two", "two")
            .addPartition("three", "three")

        assertEquals(REBUILD, list1.createDelta(table, list2).kind)
    }

    @Test
    fun list_is_different_with_different_columns() {
        val list2 = ListPartitioning(listOf("roles", "other"))
            .addPartition("one", "one")
            .addPartition("two", "two")

        assertEquals(REBUILD, list2.createDelta(table, list1).kind)
        assertEquals(REBUILD, list1.createDelta(table, list2).kind)
    }

    @Test
    fun return_none_if_equal() {
        assertEquals(NONE, hash1.createDelta(table, hash1).kind)
        assertEquals(NONE, list1.createDelta(table, list1).kind)
        assertEquals(NONE, range1.createDelta(table, range1).kind)
    }

    @Test
    fun integer_range_does_not_drift_against_quoted_readback() {
        // PostgreSQL may echo integer bounds back single-quoted ('20'); the declared side is a number (20)
        val declared = RangePartitioning(listOf("age")).addRange("twenties", 20, 29)
        val readBack = RangePartitioning(listOf("age")).addRangeWithSqlLiterals("twenties", "'20'", "'29'")

        assertEquals(NONE, declared.createDelta(table, readBack).kind)
    }

    @Test
    fun integer_list_does_not_drift_against_quoted_readback() {
        // weasel#320
        val declared = ListPartitioning(listOf("age"))
            .addPartition("twenties", 20, 21)
            .addPartition("thirties", 30, 31)

        val readBack = ListPartitioning(listOf("age"))
            .addPartitionWithSqlLiterals("twenties", "'20'", "'21'")
            .addPartitionWithSqlLiterals("thirties", "'30'", "'31'")

        assertEquals(NONE, declared.createDelta(table, readBack).kind)
    }

    @Test
    fun timestamp_range_does_not_drift_against_readback_in_another_time_zone() {
        // The same monthly bounds, rendered by PostgreSQL in a non-UTC session
        val declared = RangePartitioning(listOf("bucket_end"))
            .addRange("2026_01", OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC), OffsetDateTime.of(2026, 2, 1, 0, 0, 0, 0, ZoneOffset.UTC))

        val readBack = RangePartitioning(listOf("bucket_end"))
            .addRangeWithSqlLiterals("2026_01", "'2025-12-31 18:00:00-06'", "'2026-01-31 18:00:00-06'")

        assertEquals(NONE, declared.createDelta(table, readBack).kind)
    }

    // ------------------------------------------------------------------ added: the seam the table delta calls

    @Test
    fun partitioned_on_one_side_only_is_a_rebuild() {
        val plain = Table(DbObjectName("partitions", "people"))
        val partitioned = Table(DbObjectName("partitions", "people")).also { it.partitioning = list1 }

        assertEquals(REBUILD, PartitionIntrospection.compare(partitioned, plain).kind)
        assertEquals(REBUILD, PartitionIntrospection.compare(plain, partitioned).kind)
        assertEquals(NONE, PartitionIntrospection.compare(plain, plain).kind)
    }

    @Test
    fun an_update_writes_the_missing_partitions() {
        val expected = Table(DbObjectName("partitions", "people")).also {
            it.addColumn("roles", "varchar")
            it.partitioning = ListPartitioning(listOf("roles")).addPartition("one", "one").addPartition("two", "two").addPartition("three", "three")
        }
        val actual = Table(DbObjectName("partitions", "people")).also { it.partitioning = list1 }

        val sql = PartitionTesting.ddl { PartitionIntrospection.compare(expected, actual).writeUpdate(it, expected) }

        assertEquals("\nCREATE TABLE IF NOT EXISTS partitions.people_three partition of partitions.people for values in ('three');\n", sql)
    }
}
