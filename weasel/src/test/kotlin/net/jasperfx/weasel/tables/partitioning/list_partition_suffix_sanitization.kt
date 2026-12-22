package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * Weasel's list_partition_suffix_sanitization. The partition name is written through an identifier here, so a raw
 * suffix would be safe anyway; the sanitizing is kept because it decides the partition table's NAME, which Marten
 * and existing databases depend on.
 */
class list_partition_suffix_sanitization {
    @ParameterizedTest
    @CsvSource("tenant-a,tenant_a", "Tenant-A,tenant_a", "a.b:c@d,a_b_c_d", "already_valid,already_valid", "b_1,b_1")
    fun suffix_is_normalized_to_a_valid_identifier(input: String, expected: String) {
        assertEquals(expected, ListPartition(input).suffix)
    }

    @Test
    fun sanitization_is_idempotent_so_the_parse_round_trip_stays_symmetric() {
        val once = ListPartition("tenant-a").suffix
        assertEquals(once, ListPartition(once).suffix)
    }

    @Test
    fun create_statement_uses_a_valid_table_name_but_keeps_the_exact_partition_value() {
        val table = Table("public.mt_streams")
        table.addColumn("tenant_id", "varchar")

        val ddl = PartitionTesting.ddl { ListPartition("tenant-a", "tenant-a").writeCreateStatement(it, table) }

        assertTrue(ddl.contains("mt_streams_tenant_a"))        // sanitized
        assertFalse(ddl.contains("mt_streams_tenant-a"))       // the hyphenated form is gone
        assertTrue(ddl.contains("for values in ('tenant-a')")) // the partition VALUE is still the exact tenant id
    }
}
