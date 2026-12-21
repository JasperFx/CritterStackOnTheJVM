package critterstack.weasel.tables.partitioning

import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's list_partitions. Not ported (issue #6): parse_list_partition_by_expression_with_single_value,
 * parse_list_partition_by_expression_with_multiple_values, fetch_the_existing_table,
 * fetch_the_existing_table_when_default_partition_is_off. The create tests also check the catalog's partitions.
 */
class list_partitions {
    private val schema = "part_list"
    private val theTable = Table("part_list.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("last_name", "varchar")
        addColumn("role", "varchar")
            .partitionByListValues()
            .addPartition("admin", "admin")
            .addPartition("super", "super")
            .addPartition("special", "special")
    }

    private val listing get() = theTable.partitioning as ListPartitioning

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    @Test
    fun get_table_names_with_default_partition() {
        assertEquals(listOf("people_admin", "people_super", "people_special", "people_default"), theTable.partitionTableNames())
    }

    @Test
    fun get_table_names_without_default_partition() {
        listing.enableDefaultPartition = false
        assertEquals(listOf("people_admin", "people_super", "people_special"), theTable.partitionTableNames())
    }

    @Test
    fun can_create_table() {
        val sql = theTable.toCreateSql(PostgresqlMigrator())
        assertTrue(sql.contains("part_list.people_admin"))
        assertTrue(sql.contains("part_list.people_super"))
        assertTrue(sql.contains("part_list.people_special"))
        assertTrue(sql.contains("part_list.people_default"))
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS part_list.people_admin partition of part_list.people for values in ('admin');"))

        PartitionTesting.create(theTable)
        assertEquals(
            mapOf(
                "people_admin" to "FOR VALUES IN ('admin')",
                "people_default" to "DEFAULT",
                "people_special" to "FOR VALUES IN ('special')",
                "people_super" to "FOR VALUES IN ('super')",
            ),
            PartitionTesting.partitionsOf(theTable.identifier),
        )
    }

    @Test
    fun can_create_table_with_default_partition_off() {
        listing.enableDefaultPartition = false
        val sql = theTable.toCreateSql(PostgresqlMigrator())
        assertTrue(sql.contains("part_list.people_admin"))
        assertTrue(sql.contains("part_list.people_super"))
        assertTrue(sql.contains("part_list.people_special"))
        assertFalse(sql.contains("part_list.people_default"))

        PartitionTesting.create(theTable)
        assertEquals(setOf("people_admin", "people_special", "people_super"), PartitionTesting.partitionsOf(theTable.identifier).keys)
    }

    /** Not in Weasel: a partition name past 63 bytes is clipped as PostgreSQL clips it, so the names agree with the catalog. */
    @Test
    fun a_long_partition_name_is_clipped_as_postgresql_clips_it() {
        val table = Table("part_list.a_rather_long_table_name_for_partitioned_documents")
        table.addColumn("id", "integer").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey()
            .partitionByListValues()
            .disableDefaultPartition()
            .addPartition("tenant_with_a_long_name_\u00e9t\u00e9", "one")

        val names = table.partitionTableNames()
        assertEquals(63, names.single().toByteArray(Charsets.UTF_8).size)

        PartitionTesting.create(table)
        assertEquals(names.toSet(), PartitionTesting.partitionsOf(table.identifier).keys)
    }
}
