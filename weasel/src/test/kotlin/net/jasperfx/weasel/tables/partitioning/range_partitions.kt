package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.DbObjectName
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Weasel's range_partitions, every test; fetch_existing_table reads back through the #6 seam ([PartitionIntrospection]). */
class range_partitions {
    private val schema = "part_range"
    private val theTable = Table("part_range.people").apply {
        addColumn("id", "integer").asPrimaryKey()
        addColumn("first_name", "varchar")
        addColumn("last_name", "varchar")
        addColumn("role", "varchar")
            .partitionByRange()
            .addRange("twenties", 20, 29)
            .addRange("thirties", 30, 39)
    }

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    @Test
    fun partition_table_names() {
        assertEquals(listOf("people_twenties", "people_thirties", "people_default"), theTable.partitionTableNames())
    }

    @Test
    fun write_sql_for_partition_by_list() {
        theTable.partitionByList("role")

        val sql = theTable.toCreateSql(PostgresqlMigrator())
        assertTrue(sql.contains("PARTITION BY LIST (role)"))

        PartitionTesting.create(theTable)
        assertEquals(mapOf("people_default" to "DEFAULT"), PartitionTesting.partitionsOf(theTable.identifier))
    }

    @Test
    fun create_table() {
        val sql = theTable.toCreateSql(PostgresqlMigrator())
        assertTrue(sql.contains("part_range.people_twenties"))
        assertTrue(sql.contains("part_range.people_thirties"))
        assertTrue(sql.contains("part_range.people_default"))
        assertTrue(sql.contains("PARTITION BY RANGE (role)"))
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS part_range.people_twenties PARTITION OF part_range.people FOR VALUES FROM (20) TO (29);"))

        PartitionTesting.create(theTable)
        assertEquals(
            mapOf(
                "people_default" to "DEFAULT",
                "people_thirties" to "FOR VALUES FROM ('30') TO ('39')",
                "people_twenties" to "FOR VALUES FROM ('20') TO ('29')",
            ),
            PartitionTesting.partitionsOf(theTable.identifier),
        )
    }

    @Test
    fun fetch_existing_table() {
        PartitionTesting.create(theTable)

        val partitioning = PartitionTesting.fetchPartitioning(theTable) as RangePartitioning
        assertEquals("role", partitioning.columns.single())

        assertEquals(2, partitioning.ranges.size)
        // Weasel compares with RangePartition("twenties", "'20'", "'29'"): the read-back literals, normalized
        assertTrue(partitioning.ranges.contains(RangePartition("twenties", 20, 29)))
        assertTrue(partitioning.ranges.contains(RangePartition("thirties", 30, 39)))
        assertTrue(partitioning.hasExistingDefault)
    }

    @Test
    fun parse_expression() {
        val range = RangePartition.parse(DbObjectName("partitions", "people"), "people_twenties", "FOR VALUES FROM ('20') TO ('29')")

        assertEquals("twenties", range.suffix)
        assertEquals("'20'", range.from.toSql())
        assertEquals("'29'", range.to.toSql())
    }
}
