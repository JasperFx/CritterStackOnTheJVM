package critterstack.weasel.tables.partitioning

import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Weasel's range_partitions. Not ported (issue #6): fetch_existing_table, parse_expression. */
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
}
