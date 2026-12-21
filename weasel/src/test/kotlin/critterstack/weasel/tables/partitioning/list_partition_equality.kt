package critterstack.weasel.tables.partitioning

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Weasel's list_partition_equality. Values are typed here, not SQL literals: the "read-back" side is the text
 * PostgreSQL echoes once its quotes are gone (issue #6 does that reading), so `20` against `'20'` becomes an int 20
 * against the text "20".
 */
class list_partition_equality {
    @Test
    fun integer_value_matches_quoted_readback() {
        val declared = ListPartition("twenties", 20)
        val readBack = ListPartition("twenties", "20")

        assertTrue(declared == readBack)
    }

    @Test
    fun date_value_matches_quoted_readback_across_time_zones() {
        // Same instant, rendered by PostgreSQL in a non-UTC session time zone
        val declared = ListPartition("start", OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC))
        val readBack = ListPartition("start", "2025-12-31 18:00:00-06")

        assertTrue(declared == readBack)
        assertTrue(ListPartition("start", "2026-01-01 00:00:00+00") == readBack)
    }

    @Test
    fun not_equal_when_a_value_differs() {
        assertFalse(ListPartition("twenties", 20) == ListPartition("twenties", 21))
    }

    @Test
    fun not_equal_when_suffix_differs() {
        assertFalse(ListPartition("twenties", 20) == ListPartition("thirties", 20))
    }

    @Test
    fun get_hashcode_is_consistent_with_equals_across_quoting() {
        assertEquals(ListPartition("twenties", 20).hashCode(), ListPartition("twenties", "20").hashCode())
    }

    @Test
    fun get_hashcode_hashes_element_values_not_the_array_reference() {
        val one = ListPartition("admin", "admin", "super")
        val two = ListPartition("admin", "admin", "super")

        assertEquals(one.hashCode(), two.hashCode())
    }
}
