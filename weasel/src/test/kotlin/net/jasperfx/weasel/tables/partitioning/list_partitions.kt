package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.toCreateSql
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.DbObjectName
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's list_partitions, every test. The create tests also check the catalog's partitions; the fetch tests read
 * the partitioning back through the #6 seam ([PartitionIntrospection]).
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

    @Test
    fun parse_list_partition_by_expression_with_single_value() {
        val partition = ListPartition.parse(DbObjectName("projections", "people"), "people_admin", "FOR VALUES IN ('admin')")
        assertEquals("admin", partition.suffix)
        assertEquals("'admin'", partition.values.single().toSql())
    }

    @Test
    fun parse_list_partition_by_expression_with_multiple_values() {
        val partition = ListPartition.parse(DbObjectName("projections", "people"), "people_admin", "FOR VALUES IN ('admin', 'super_user')")
        assertEquals("admin", partition.suffix)
        assertEquals(listOf("'admin'", "'super_user'"), partition.values.map { it.toSql() })
    }

    @Test
    fun fetch_the_existing_table() {
        PartitionTesting.create(theTable)

        val partitioning = PartitionTesting.fetchPartitioning(theTable) as ListPartitioning
        assertEquals("role", partitioning.columns.single())

        assertEquals(3, partitioning.partitions.size)
        assertTrue(partitioning.partitions.contains(ListPartition("admin", "admin")))
        assertTrue(partitioning.partitions.contains(ListPartition("super", "super")))
        assertTrue(partitioning.partitions.contains(ListPartition("special", "special")))

        assertTrue(partitioning.hasExistingDefault)
    }

    @Test
    fun fetch_the_existing_table_when_default_partition_is_off() {
        listing.enableDefaultPartition = false
        PartitionTesting.create(theTable)

        val partitioning = PartitionTesting.fetchPartitioning(theTable) as ListPartitioning
        assertEquals("role", partitioning.columns.single())

        assertEquals(3, partitioning.partitions.size)
        assertTrue(partitioning.partitions.contains(ListPartition("admin", "admin")))
        assertTrue(partitioning.partitions.contains(ListPartition("super", "super")))
        assertTrue(partitioning.partitions.contains(ListPartition("special", "special")))

        assertFalse(partitioning.hasExistingDefault)
    }

    /** Added: a value holding a comma, a quote and a parenthesis reads back as the one value it is. */
    @Test
    fun a_value_with_a_comma_a_quote_and_a_parenthesis_reads_back_whole() {
        val table = Table("part_list.people").apply {
            addColumn("id", "integer").asPrimaryKey()
            addColumn("role", "varchar").partitionByListValues().addPartition("odd", "a, b", "O'Brien (x)")
        }
        PartitionTesting.create(table)

        val partitioning = PartitionTesting.fetchPartitioning(table) as ListPartitioning
        assertEquals(listOf(ListPartition("odd", "a, b", "O'Brien (x)")), partitioning.partitions)
        assertEquals(PartitionComparison.Kind.NONE, PartitionTesting.compare(table).kind)
    }

    /** Added: the seam appends ONE statement, so it composes with others in one round trip (SchemaMigration.determine). */
    @Test
    fun the_partition_read_is_one_statement_of_a_composite() {
        PartitionTesting.create(theTable)
        val plain = Table("part_list.plain").apply { addColumn("id", "integer").asPrimaryKey() }
        PartitionTesting.create(plain)

        val builder = net.jasperfx.weasel.CommandBuilder()
        PartitionIntrospection.configureQueryCommand(builder, theTable)
        builder.startNewCommand()
        PartitionIntrospection.configureQueryCommand(builder, plain)
        builder.startNewCommand()
        PartitionIntrospection.configureQueryCommand(builder, theTable)

        net.jasperfx.weasel.testing.Db.connect().use { c ->
            c.prepareStatement(builder.compose(null)).use { ps ->
                builder.bind(ps)
                val results = net.jasperfx.weasel.schema.IntrospectionResults(ps)
                assertEquals(3, (PartitionIntrospection.read(results, theTable) as ListPartitioning).partitions.size)
                assertNull(PartitionIntrospection.read(results, plain))
                assertTrue((PartitionIntrospection.read(results, theTable) as ListPartitioning).hasExistingDefault)
            }
        }
    }
}
