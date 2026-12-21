package critterstack.weasel.tables.partitioning

import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.tables.indexes.IndexSeam
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's Tables/partitioning/rebuilding_a_table_to_change_its_partitioning.cs (weasel#871): a change of
 * partitioning rebuilds the table, and nothing (primary key, index) is changed on the old, still-partitioned table
 * first. Through the #6 seam: [PartitionIntrospection.compare] is the REBUILD, [PartitionComparison.writeUpdate] the
 * rebuild; afterwards neither the partitioning nor the indexes ([IndexSeam]) differ and the rows are all there.
 * Schema `ip6_rebuilds`.
 */
class rebuilding_a_table_to_change_its_partitioning {
    private val schema = "ip6_rebuilds"

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    private fun partitionedEvents() = Table("ip6_rebuilds.events").apply {
        addColumn("seq_id", "bigint").asPrimaryKey()
        addColumn("is_archived", "boolean").asPrimaryKey().defaultValueByExpression("false")
            .partitionByListValues()
            .addPartition("archived", true)
        addColumn("data", "varchar")
        indexes.add(IndexDefinition("idx_events_data").againstColumns("data", "is_archived"))
    }

    private fun unpartitionedEvents() = Table("ip6_rebuilds.events").apply {
        addColumn("seq_id", "bigint").asPrimaryKey()
        addColumn("is_archived", "boolean").defaultValueByExpression("false")
        addColumn("data", "varchar")
        indexes.add(IndexDefinition("idx_events_data").againstColumns("data"))
    }

    private fun insertRows() = Db.exec("insert into ip6_rebuilds.events (seq_id, is_archived, data) values (1, false, 'one'), (2, true, 'two')")
    private fun countRows() = Db.scalarLong("select count(*) from ip6_rebuilds.events")

    private fun primaryKeyColumns(): List<String> = Db.connect().use { c ->
        c.prepareStatement(
            "select a.attname from pg_index i join pg_class t on t.oid = i.indrelid join pg_namespace n on n.oid = t.relnamespace " +
                "cross join lateral unnest(i.indkey) with ordinality as k(attnum, ord) join pg_attribute a on a.attrelid = t.oid and a.attnum = k.attnum " +
                "where n.nspname = ? and t.relname = 'events' and i.indisprimary order by k.ord",
        ).use { ps -> ps.setString(1, schema); ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
    }

    @Test
    fun remove_partitioning_when_the_primary_key_loses_the_partition_column() {
        PartitionTesting.create(partitionedEvents())
        insertRows()

        val expected = unpartitionedEvents()
        assertEquals(PartitionComparison.Kind.REBUILD, PartitionTesting.applyPartitionDelta(expected).kind)

        assertEquals(PartitionComparison.Kind.NONE, PartitionTesting.compare(expected).kind)
        assertFalse(IndexSeam.changes(expected).hasChanges)
        assertEquals(listOf("seq_id"), primaryKeyColumns())
        assertEquals(2L, countRows())
    }

    @Test
    fun add_partitioning_when_the_primary_key_gains_the_partition_column() {
        PartitionTesting.create(unpartitionedEvents())
        insertRows()

        val expected = partitionedEvents()
        assertEquals(PartitionComparison.Kind.REBUILD, PartitionTesting.applyPartitionDelta(expected).kind)

        assertEquals(PartitionComparison.Kind.NONE, PartitionTesting.compare(expected).kind)
        assertFalse(IndexSeam.changes(expected).hasChanges)
        assertEquals(listOf("seq_id", "is_archived"), primaryKeyColumns())
        assertEquals(2L, countRows())
    }

    @Test
    fun the_rebuild_makes_no_primary_key_or_index_changes_against_the_old_table() {
        val expected = unpartitionedEvents()
        val delta = PartitionIntrospection.compare(expected, partitionedEvents())
        assertEquals(PartitionComparison.Kind.REBUILD, delta.kind)

        val ddl = PartitionTesting.ddl { delta.writeUpdate(it, expected) }

        val copyAside = ddl.indexOf("create table ip6_rebuilds.events_temp")
        assertTrue(copyAside >= 0, ddl)

        val beforeTheRebuild = ddl.substring(0, copyAside)
        assertFalse(beforeTheRebuild.contains("constraint"), beforeTheRebuild)
        assertFalse(beforeTheRebuild.contains("index", ignoreCase = true), beforeTheRebuild)
    }
}
