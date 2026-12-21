package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Weasel's managed_list_partitions, the part that is DDL. Weasel's tests drive the registry and the partitions through
 * the database (`ResetValues`, `InitializeAsync`, `AddPartitionToAllTables`, `DropPartitionFromAllTables*`, and
 * `FetchExistingTablesAsync` to look): all issue #6. Ported here, adapted to publish the registry in memory and
 * create the tables from their DDL: migrate_tables_smoke_test, managed_partition_with_default_suffix_is_idempotent,
 * bucketed_values_registered_together_share_one_partition. Every other test in the class is not ported (issue #6).
 */
class managed_list_partitions {
    private val schema = "part_managed"
    private val manager = ManagedListPartitions("Partitions", DbObjectName(schema, "partitions"))

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    /** Weasel's `People` feature: two tables list-partitioned by `color` through the one manager. */
    private fun managedTable(name: String) = Table(DbObjectName(schema, name)).apply {
        addColumn("name", "varchar").asPrimaryKey()
        addColumn("color", "varchar").asPrimaryKey().notNull()
        partitionByList("color").usePartitionManager(manager)
    }

    private val teams = managedTable("teams")
    private val players = managedTable("players")

    private fun applyAll() {
        PartitionTesting.create(manager.table)
        PartitionTesting.create(teams)
        PartitionTesting.create(players)
    }

    private fun suffixesOf(table: Table) =
        PartitionTesting.partitionsOf(table.identifier).keys.map { it.removePrefix(table.identifier.name.value + "_") }.sorted()

    @Test
    fun migrate_tables_smoke_test() {
        manager.publishValues(mapOf("red" to "red", "green" to "green", "blue" to "blue"))

        applyAll()

        assertEquals(listOf("blue", "green", "red"), suffixesOf(teams))
        assertEquals(listOf("blue", "green", "red"), suffixesOf(players))
        assertFalse(PartitionTesting.partitionsOf(teams.identifier).containsValue("DEFAULT"), "a manager owns the set: no default partition")
    }

    @Test
    fun managed_partition_with_default_suffix_is_idempotent() {
        // Marten's *DEFAULT* tenant: value "*DEFAULT*", suffix "default". Its partition is a VALUE partition named
        // <table>_default, not PostgreSQL's DEFAULT partition, and re-applying must not fail with 42P07.
        manager.publishValues(mapOf("tenant1" to "tenant1", "*DEFAULT*" to "default"))

        applyAll()

        assertEquals(listOf("default", "tenant1"), suffixesOf(teams))
        assertEquals("FOR VALUES IN ('*DEFAULT*')", PartitionTesting.partitionsOf(teams.identifier)["teams_default"])

        applyAll()
    }

    @Test
    fun bucketed_values_registered_together_share_one_partition() {
        // weasel#391: values sharing one suffix land in ONE partition carrying every member's value
        manager.publishValues(mapOf("smalla" to "shared_bucket", "smallb" to "shared_bucket"))

        applyAll()

        assertEquals(mapOf("teams_shared_bucket" to "FOR VALUES IN ('smalla', 'smallb')"), PartitionTesting.partitionsOf(teams.identifier))
        assertEquals(mapOf("players_shared_bucket" to "FOR VALUES IN ('smalla', 'smallb')"), PartitionTesting.partitionsOf(players.identifier))
    }

    @Test
    fun suffixes_that_sanitize_alike_share_one_partition() {
        // Deviation from Weasel, which grouped the manager's partitions by the RAW suffix: "a-b" and "a_b" both name
        // the partition <table>_a_b, so two CREATE ... IF NOT EXISTS would silently drop the second value
        manager.publishValues(mapOf("one" to "a-b", "two" to "a_b"))

        assertEquals(listOf(ListPartition("a_b", "one", "two")), manager.partitions())

        applyAll()
        assertEquals(mapOf("teams_a_b" to "FOR VALUES IN ('one', 'two')"), PartitionTesting.partitionsOf(teams.identifier))
    }

    @Test
    fun a_null_suffix_means_the_value_lower_cased() {
        manager.publishValues(mapOf("Red" to null, "BLUE" to "Navy"))

        assertEquals(mapOf("Red" to "red", "BLUE" to "navy"), manager.values)
    }
}
