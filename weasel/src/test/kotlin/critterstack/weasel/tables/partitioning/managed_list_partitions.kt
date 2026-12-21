package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import java.util.UUID

/**
 * Weasel's Tables/partitioning/managed_list_partitions.cs, every test, against the registry and partition operations
 * of [ManagedListPartitions] (issue #6). The database is [ManagedListDatabase]: until the table delta lands,
 * "apply" runs the tables' `IF NOT EXISTS` DDL and "fetch" reads the partitioning through the seam. The two tests
 * whose point is a no-op migration over the managed tables need the table delta (`SchemaMigration.determine` over a
 * `Table`) and are disabled until it is merged. Schema `ip6_managed_lists`, reset per test.
 */
class managed_list_partitions {
    private val schema = "ip6_managed_lists"

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    private fun database(ignorePartitionsInMigration: Boolean = false) = ManagedListDatabase(schema, ignorePartitionsInMigration)

    private fun ManagedListDatabase.suffixes(name: String): List<String> {
        val partitioning = fetchExistingTables().single { it.identifier.name.value == name }.partitioning as ListPartitioning
        assertFalse(partitioning.hasExistingDefault)
        return partitioning.partitions.map { it.suffix }.sorted()
    }

    private fun partitionExists(parent: String, suffix: String) = ManagedCatalog.tableExists(schema, "${parent}_$suffix")
    private fun partitionValues(parent: String, suffix: String) = ManagedCatalog.partitionValues(schema, "${parent}_$suffix")
    private fun teamNames() = ManagedCatalog.column(DbObjectName(schema, "teams"), "name", "name")

    private fun insertTeam(name: String, color: String) =
        Db.exec("insert into ip6_managed_lists.teams (name, color) values (?, ?)", name, color)

    private fun partitionOfTeam(name: String): String =
        Db.connect().use { c ->
            c.prepareStatement("select tableoid::regclass::text from ip6_managed_lists.teams where name = ?").use { ps ->
                ps.setString(1, name)
                ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
            }
        }

    private fun rgb() = mapOf("red" to "red", "green" to "green", "blue" to "blue")

    @Test
    fun can_load_values_smoke_test() {
        val database = database()
        database.partitions.resetValues(database, rgb())
        assertEquals(rgb(), ManagedCatalog.registry(database.partitions.table.identifier))
    }

    @Test
    fun initialize_smoke_test() {
        val database = database()
        database.partitions.resetValues(database, rgb())

        val fresh = database()
        fresh.partitions.initialize(fresh)

        for ((value, suffix) in rgb()) assertEquals(suffix, fresh.partitions.values[value])
    }

    @Test
    fun migrate_tables_smoke_test() {
        val database = database()
        database.partitions.resetValues(database, rgb())

        database.applyAllConfiguredChanges()

        assertEquals(listOf("blue", "green", "red"), database.suffixes("teams"))
        assertEquals(listOf("blue", "green", "red"), database.suffixes("players"))
    }

    @Test
    fun managed_partition_with_default_suffix_is_idempotent() {
        // Marten's *DEFAULT* tenant: value "*DEFAULT*", suffix "default". Its partition is a VALUE partition named
        // <table>_default, not PostgreSQL's DEFAULT partition, and re-applying must not fail with 42P07
        val database = database()
        database.partitions.resetValues(database, mapOf("tenant1" to "tenant1", "*DEFAULT*" to "default"))

        database.applyAllConfiguredChanges()

        assertEquals(listOf("default", "tenant1"), database.suffixes("teams"))
        assertEquals("FOR VALUES IN ('*DEFAULT*')", PartitionTesting.partitionsOf(database.teams.identifier)["teams_default"])

        // No pending partition change, and a second apply does not throw
        assertEquals(PartitionComparison.Kind.NONE, PartitionTesting.compare(database.teams).kind)
        database.applyAllConfiguredChanges()
    }

    @Test
    fun migrate_tables_smoke_test_with_variable_value_and_tenant_id() {
        val database = database()
        val partitions = mapOf(UUID.randomUUID().toString() to "red", UUID.randomUUID().toString() to "green", UUID.randomUUID().toString() to "blue")

        database.partitions.addPartitionToAllTables(database, partitions)

        database.applyAllConfiguredChanges()

        assertEquals(listOf("blue", "green", "red"), database.suffixes("teams"))
        assertEquals(listOf("blue", "green", "red"), database.suffixes("players"))
    }

    @Test
    fun apply_additive_migration() {
        val database = database()
        database.partitions.resetValues(database, rgb())
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, "purple", "purple")

        assertEquals(listOf("blue", "green", "purple", "red"), database.suffixes("teams"))
        assertEquals(listOf("blue", "green", "purple", "red"), database.suffixes("players"))
    }

    @Test
    fun remove_partitions_at_runtime_smoke_test() {
        val database = database()
        database.partitions.resetValues(database, rgb())
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, "purple", "purple")
        database.partitions.dropPartitionFromAllTables(database, listOf("red"))

        assertEquals(listOf("blue", "green", "purple"), database.suffixes("teams"))
        assertEquals(listOf("blue", "green", "purple"), database.suffixes("players"))
    }

    @Test
    fun remove_partitions_by_value_at_runtime_smoke_test() {
        val database = database()
        database.partitions.resetValues(database, mapOf("red" to "red_suffix", "green" to "green_suffix", "blue" to "blue_suffix"))
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, "purple", "purple_suffix")
        database.partitions.dropPartitionFromAllTablesForValue(database, "red")

        assertEquals(listOf("blue_suffix", "green_suffix", "purple_suffix"), database.suffixes("teams"))
        assertEquals(listOf("blue_suffix", "green_suffix", "purple_suffix"), database.suffixes("players"))
    }

    @Test
    fun remove_partition_with_hyphenated_suffix_is_symmetric_with_create() {
        // weasel#338: the drop path names the partition with the SANITIZED suffix, as the create path does
        val database = database()
        val tenantId = UUID.randomUUID().toString()
        val sanitized = tenantId.replace('-', '_').lowercase()

        database.partitions.resetValues(database, mapOf(tenantId to tenantId))
        database.applyAllConfiguredChanges()

        assertTrue(partitionExists("teams", sanitized))
        assertTrue(partitionExists("players", sanitized))

        database.partitions.dropPartitionFromAllTablesForValue(database, tenantId)

        assertFalse(partitionExists("teams", sanitized))
        assertFalse(partitionExists("players", sanitized))
    }

    @Test
    fun drop_partition_when_parent_table_is_not_physically_present() {
        // weasel#344: a configured parent never migrated onto this database is skipped, and the registry row still goes
        val database = database()
        database.partitions.resetValues(database, mapOf("red" to "red"))

        assertFalse(ManagedCatalog.tableExists(schema, "teams"))
        assertFalse(ManagedCatalog.tableExists(schema, "players"))

        assertDoesNotThrow { database.partitions.dropPartitionFromAllTables(database, listOf("red")) }

        database.partitions.forceReload()
        database.partitions.initialize(database)
        assertFalse(database.partitions.values.containsKey("red"))
    }

    @Test
    fun apply_additive_migration_2() {
        val database = database()
        database.partitions.resetValues(database, rgb())
        database.applyAllConfiguredChanges()

        // A new instance of the database
        val fresh = database()
        fresh.partitions.addPartitionToAllTables(fresh, "purple", "purple")

        assertEquals(listOf("blue", "green", "purple", "red"), fresh.suffixes("teams"))
        assertEquals(listOf("blue", "green", "purple", "red"), fresh.suffixes("players"))
    }

    @Test
    @Disabled("needs the table delta port: the no-op is a whole-table SchemaMigration over the managed tables")
    fun ignore_partitions_in_migration_no_destructive_rebuild_over_existing_partitions() {
        // JasperFx/marten#4706
        val database = database(ignorePartitionsInMigration = true)
        database.partitions.resetValues(database, rgb())
        database.applyAllConfiguredChanges()

        val migration = Db.connect().use { SchemaMigration.determine(it, database.allObjects()) }
        assertEquals(SchemaPatchDifference.NONE, migration.difference)

        Db.connect().use { PostgresqlMigrator().applyAll(it, migration, AutoCreate.CREATE_OR_UPDATE) }
    }

    @Test
    fun additive_partition_add_still_works_when_partitions_are_ignored_in_migration() {
        val database = database(ignorePartitionsInMigration = true)
        database.partitions.resetValues(database, mapOf("red" to "red", "green" to "green"))
        database.applyAllConfiguredChanges()

        val suffix = "added_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8)
        database.partitions.addPartitionToAllTables(database, suffix, suffix)

        assertTrue(partitionExists("teams", suffix))
        assertTrue(partitionExists("players", suffix))
    }

    @Test
    @Disabled("needs the table delta port: the no-op is a whole-table SchemaMigration over the managed tables")
    fun additive_partition_provisioning_restores_ignore_partitions_flag() {
        // JasperFx/marten#4713
        val database = database(ignorePartitionsInMigration = true)
        database.partitions.resetValues(database, mapOf("red" to "red"))
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, "green", "green")

        for (table in database.tables) assertTrue(table.ignorePartitionsInMigration, "${table.identifier} must keep ignorePartitionsInMigration")

        val migration = Db.connect().use { SchemaMigration.determine(it, database.allObjects()) }
        assertEquals(SchemaPatchDifference.NONE, migration.difference)
        Db.connect().use { PostgresqlMigrator().applyAll(it, migration, AutoCreate.CREATE_OR_UPDATE) }
    }

    @Test
    fun adds_requested_partition_even_when_table_has_partitions_outside_the_managers_set() {
        val database = database()
        database.partitions.resetValues(database, mapOf("red" to "red"))
        database.applyAllConfiguredChanges()

        // A partition this database holds that the manager does not know: another shard's tenant
        Db.exec("create table ip6_managed_lists.teams_orphan partition of ip6_managed_lists.teams for values in ('orphan')")
        Db.exec("create table ip6_managed_lists.players_orphan partition of ip6_managed_lists.players for values in ('orphan')")

        val fresh = database()
        fresh.partitions.addPartitionToAllTables(fresh, "blue", "blue")

        assertTrue(partitionExists("teams", "blue"))
        assertTrue(partitionExists("players", "blue"))
        assertTrue(partitionExists("teams", "red"))
        assertTrue(partitionExists("teams", "orphan"))
    }

    @Test
    fun bucketed_values_registered_together_share_one_partition() {
        // weasel#391
        val database = database()
        database.partitions.resetValues(database, emptyMap())
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, mapOf("smalla" to "shared_bucket", "smallb" to "shared_bucket"))

        assertEquals(listOf("smalla", "smallb"), partitionValues("teams", "shared_bucket"))
        assertEquals(listOf("smalla", "smallb"), partitionValues("players", "shared_bucket"))
    }

    @Test
    fun bucketed_values_registered_separately_share_one_partition() {
        // weasel#391: the second member used to be swallowed by CREATE TABLE IF NOT EXISTS
        val database = database()
        database.partitions.resetValues(database, emptyMap())
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, "smalla", "shared_bucket")
        database.partitions.addPartitionToAllTables(database, "smallb", "shared_bucket")

        assertEquals(listOf("smalla", "smallb"), partitionValues("teams", "shared_bucket"))

        insertTeam("Lions", "smalla")
        insertTeam("Tigers", "smallb")

        assertEquals("ip6_managed_lists.teams_shared_bucket", partitionOfTeam("Lions"))
        assertEquals("ip6_managed_lists.teams_shared_bucket", partitionOfTeam("Tigers"))
    }

    @Test
    fun widening_a_bucket_preserves_the_rows_already_in_it() {
        val database = database()
        database.partitions.resetValues(database, emptyMap())
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, "smalla", "shared_bucket")
        insertTeam("Lions", "smalla")

        database.partitions.addPartitionToAllTables(database, "smallb", "shared_bucket")

        assertEquals(listOf("Lions"), teamNames())
        assertEquals("ip6_managed_lists.teams_shared_bucket", partitionOfTeam("Lions"))

        insertTeam("Tigers", "smallb")
        assertEquals("ip6_managed_lists.teams_shared_bucket", partitionOfTeam("Tigers"))
        assertEquals(listOf("Lions", "Tigers"), teamNames())
    }

    @Test
    fun dropping_one_bucket_member_preserves_the_other_members_data() {
        val database = database()
        database.partitions.resetValues(database, emptyMap())
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, "smalla", "shared_bucket")
        database.partitions.addPartitionToAllTables(database, "smallb", "shared_bucket")
        insertTeam("Lions", "smalla")
        insertTeam("Tigers", "smallb")

        database.partitions.dropPartitionFromAllTablesForValue(database, "smalla")

        assertEquals(listOf("smallb"), partitionValues("teams", "shared_bucket"))
        assertEquals(listOf("Tigers"), teamNames())

        insertTeam("Bears", "smallb")
        assertEquals(listOf("Bears", "Tigers"), teamNames())

        database.partitions.forceReload()
        database.partitions.initialize(database)
        assertFalse(database.partitions.values.containsKey("smalla"))
        assertTrue(database.partitions.values.containsKey("smallb"))
    }

    @Test
    fun the_partition_is_released_only_with_the_last_bucket_member() {
        val database = database()
        database.partitions.resetValues(database, emptyMap())
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, "smalla", "shared_bucket")
        database.partitions.addPartitionToAllTables(database, "smallb", "shared_bucket")

        database.partitions.dropPartitionFromAllTablesForValue(database, "smalla")
        assertTrue(partitionExists("teams", "shared_bucket"))

        database.partitions.dropPartitionFromAllTablesForValue(database, "smallb")
        assertFalse(partitionExists("teams", "shared_bucket"))
        assertFalse(partitionExists("players", "shared_bucket"))
    }

    @Test
    fun dropping_by_suffix_takes_the_values_out_of_the_partition_map() {
        // weasel#892
        val database = database()
        database.partitions.resetValues(database, rgb())
        database.applyAllConfiguredChanges()

        database.partitions.dropPartitionFromAllTables(database, listOf("red", "green"))

        assertEquals(setOf("blue"), database.partitions.values.keys)
        assertEquals(listOf("blue"), database.partitions.partitions().map { it.suffix })

        database.partitions.forceReload()
        database.partitions.initialize(database)
        assertEquals(setOf("blue"), database.partitions.values.keys)
    }

    @Test
    fun dropping_the_last_value_of_a_partition_takes_it_out_of_the_partition_map() {
        val database = database()
        database.partitions.resetValues(database, mapOf("red" to "red", "blue" to "blue"))
        database.applyAllConfiguredChanges()

        database.partitions.dropPartitionFromAllTablesForValue(database, "red")

        assertEquals(setOf("blue"), database.partitions.values.keys)

        // Weasel's ArgumentOutOfRangeException
        assertThrows<IllegalArgumentException> { database.partitions.dropPartitionFromAllTablesForValue(database, "red") }
    }

    @Test
    fun dropping_a_bucket_by_suffix_takes_every_member_out_of_the_partition_map() {
        val database = database()
        database.partitions.resetValues(database, emptyMap())
        database.applyAllConfiguredChanges()

        database.partitions.addPartitionToAllTables(database, "smalla", "shared_bucket")
        database.partitions.addPartitionToAllTables(database, "smallb", "shared_bucket")
        database.partitions.addPartitionToAllTables(database, "big", "big")

        database.partitions.dropPartitionFromAllTables(database, listOf("shared_bucket"))

        assertEquals(setOf("big"), database.partitions.values.keys)
        assertFalse(partitionExists("teams", "shared_bucket"))
    }

    // ------------------------------------------------------------------ added in #5, in memory

    @Test
    fun suffixes_that_sanitize_alike_share_one_partition() {
        // Deviation from Weasel, which grouped the manager's partitions by the RAW suffix: "a-b" and "a_b" both name
        // the partition <table>_a_b, so two CREATE ... IF NOT EXISTS would silently drop the second value
        val database = database()
        database.partitions.resetValues(database, mapOf("one" to "a-b", "two" to "a_b"))

        assertEquals(listOf(ListPartition("a_b", "one", "two")), database.partitions.partitions())

        database.applyAllConfiguredChanges()
        assertEquals(mapOf("teams_a_b" to "FOR VALUES IN ('one', 'two')"), PartitionTesting.partitionsOf(database.teams.identifier))
    }

    @Test
    fun a_null_suffix_means_the_value_lower_cased() {
        val database = database()
        database.partitions.publishValues(mapOf("Red" to null, "BLUE" to "Navy"))

        assertEquals(mapOf("Red" to "red", "BLUE" to "navy"), database.partitions.values)
    }
}
