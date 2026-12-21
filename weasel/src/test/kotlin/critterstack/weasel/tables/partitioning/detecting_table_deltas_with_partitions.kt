package critterstack.weasel.tables.partitioning

import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.tables.ForeignKey
import critterstack.weasel.tables.indexes.IndexDeltasDetectionContext
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Weasel's Tables/partitioning/detecting_table_deltas_with_partitions.cs: an existing table gains partitioning. The
 * partition half of the delta, through the #6 seam: [PartitionIntrospection.compare] reads it as a REBUILD (Weasel's
 * table delta reports it as an update), and [PartitionComparison.writeUpdate] rebuilds the table (lock, copy aside,
 * drop, create, copy back), after which the partitioning reads back as declared and the rows are all there. Weasel's
 * `AssertNoDeltasAfterPatching` compares the whole table; here the partition half. The test with a foreign key to
 * another partitioned table is about the whole database matching (the table delta). Schema `ip6_partition_deltas`.
 */
internal class detecting_table_deltas_with_partitions : IndexDeltasDetectionContext("ip6_partition_deltas", "people") {
    private var id = 0

    private fun addRow(firstName: String, lastName: String, userName: String = "${firstName}_$lastName") =
        Db.exec("insert into ip6_partition_deltas.people (id, first_name, last_name, user_name) values (?, ?, ?, ?)", ++id, firstName, lastName, userName)

    private fun count() = Db.scalarLong("select count(*) from ip6_partition_deltas.people")

    private fun assertRebuild() = assertEquals(PartitionComparison.Kind.REBUILD, PartitionTesting.compare(theTable).kind)

    /** Apply the rebuild, then find the partitioning as declared. */
    private fun assertNoPartitionDeltasAfterPatching(conn: java.sql.Connection? = null) {
        assertEquals(PartitionComparison.Kind.REBUILD, PartitionTesting.applyPartitionDelta(theTable, conn).kind)
        assertEquals(PartitionComparison.Kind.NONE, PartitionTesting.compare(theTable, conn).kind)
    }

    @Test
    fun no_partition_to_list_partition() {
        createSchemaObjectInDatabase()

        theTable.modifyColumn("last_name").asPrimaryKey()
        theTable.partitionByList("last_name")
            .addPartition("Miller", "Miller")
            .addPartition("May", "May")
            .addPartition("Smith", "Smith")

        assertRebuild()
    }

    @Test
    fun apply_migration_to_list_partitioned() {
        createSchemaObjectInDatabase()

        theTable.modifyColumn("last_name").asPrimaryKey()
        theTable.partitionByList("last_name")
            .addPartition("Miller", "Miller")
            .addPartition("May", "May")
            .addPartition("Smith", "Smith")

        assertRebuild()
        assertNoPartitionDeltasAfterPatching()
    }

    @Test
    fun apply_migration_to_list_partitioned_with_data() {
        createSchemaObjectInDatabase()

        theTable.modifyColumn("last_name").asPrimaryKey()
        theTable.partitionByList("last_name")
            .addPartition("Miller", "Miller")
            .addPartition("May", "May")
            .addPartition("Smith", "Smith")

        addRow("Jeremy", "Miller")
        addRow("Lindsey", "Miller")
        addRow("Russell", "May")
        addRow("Tyler", "May")

        assertRebuild()
        assertNoPartitionDeltasAfterPatching()

        assertEquals(4L, count())
    }

    @Test
    fun apply_migration_to_list_partitioned_with_data_with_no_default_partitioning() {
        createSchemaObjectInDatabase()

        theTable.modifyColumn("last_name").asPrimaryKey()
        theTable.partitionByList("last_name")
            .disableDefaultPartition()
            .addPartition("Miller", "Miller")
            .addPartition("May", "May")
            .addPartition("Smith", "Smith")

        addRow("Jeremy", "Miller")
        addRow("Lindsey", "Miller")
        addRow("Russell", "May")
        addRow("Tyler", "May")

        assertRebuild()
        assertNoPartitionDeltasAfterPatching()

        assertEquals(4L, count())
    }

    @Test
    fun no_partition_to_hash_partition() {
        createSchemaObjectInDatabase()

        theTable.modifyColumn("last_name").asPrimaryKey()
        theTable.partitionByHash(HashPartitioning(listOf("last_name"), listOf("one", "two", "three")))

        assertRebuild()
    }

    @Test
    fun apply_migration_to_hash_partitioned() {
        createSchemaObjectInDatabase()

        theTable.modifyColumn("last_name").asPrimaryKey()
        theTable.partitionByHash(HashPartitioning(listOf("last_name"), listOf("one", "two", "three")))

        assertRebuild()
        assertNoPartitionDeltasAfterPatching()
    }

    @Test
    fun no_partition_to_range_partition() {
        createSchemaObjectInDatabase()

        theTable.modifyColumn("first_name").asPrimaryKey()
        // Weasel passes "'m'" and "'mz'": since weasel#416 those are values holding the quotes, and so are these
        theTable.partitionByRange("first_name").addRange("m", "'m'", "'mz'")

        assertRebuild()
    }

    @Test
    fun apply_migration_to_range_partitioned() {
        createSchemaObjectInDatabase()

        theTable.modifyColumn("first_name").asPrimaryKey()
        theTable.partitionByRange("first_name").addRange("m", "'m'", "'mz'")

        assertRebuild()
        assertNoPartitionDeltasAfterPatching()
    }

    /** PostgreSQL renders the read-back timestamptz bounds in the session time zone: still no drift. */
    @Test
    fun apply_migration_to_range_partitioned_by_timestamptz_in_non_utc_session() {
        Db.connect().use { conn ->
            Db.execOn(conn, "set timezone to 'America/Chicago'")

            createSchemaObjectInDatabase()

            theTable.modifyColumn("created_datetime_offset").asPrimaryKey()
            theTable.partitionByRange("created_datetime_offset")
                .addRange("2026_01", OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC), OffsetDateTime.of(2026, 2, 1, 0, 0, 0, 0, ZoneOffset.UTC))
                .addRange("2026_02", OffsetDateTime.of(2026, 2, 1, 0, 0, 0, 0, ZoneOffset.UTC), OffsetDateTime.of(2026, 3, 1, 0, 0, 0, 0, ZoneOffset.UTC))

            assertEquals(PartitionComparison.Kind.REBUILD, PartitionTesting.compare(theTable, conn).kind)
            assertNoPartitionDeltasAfterPatching(conn)
        }
    }

    @Test
    fun apply_migration_to_range_partitioned_with_other_table_changes() {
        createSchemaObjectInDatabase()

        addRow("Jeremy", "Miller")
        addRow("Lindsey", "Miller")
        addRow("Russell", "May")
        addRow("Tyler", "May")

        theTable.addColumn("stuff", "varchar")
        theTable.modifyColumn("first_name").asPrimaryKey()
        theTable.partitionByRange("first_name").addRange("m", "'m'", "'mz'")

        assertRebuild()
        assertNoPartitionDeltasAfterPatching()

        assertEquals(4L, count())
    }

    @Test
    @Disabled("needs the table delta port: the database matching its configuration is the whole-table delta of both tables")
    fun apply_migration_to_list_partitioned_with_foreign_key_to_other_partitioned_table() {
        theTable.modifyColumn("last_name").asPrimaryKey()
        theOtherTable.modifyColumn("last_name").asPrimaryKey()

        theTable.partitionByList("last_name").addPartition("Miller", "Miller").addPartition("May", "May").addPartition("Smith", "Smith")
        theOtherTable.partitionByList("last_name").addPartition("Miller", "Miller").addPartition("May", "May").addPartition("Smith", "Smith")

        theTable.foreignKeys.add(ForeignKey("fk_other").apply {
            columnNames = listOf("id", "last_name")
            linkedNames = listOf("id", "last_name")
            linkedTable = theOtherTable.identifier
        })

        createSchemaObjectInDatabase(theOtherTable)
        createSchemaObjectInDatabase(theTable)

        val migration = Db.connect().use { SchemaMigration.determine(it, theTable, theOtherTable) }
        assertEquals(SchemaPatchDifference.NONE, migration.difference)
    }
}
