package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import net.jasperfx.weasel.testing.Db
import java.util.UUID
import java.util.concurrent.Executors
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Weasel's managed_range_partitions, every test. The window, the DDL, the partition half of the migration delta
 * (through the #6 seam, [PartitionIntrospection.compare], where Weasel reads `TableDelta.PartitionDelta`) and the
 * out-of-band [ManagedRangePartitions.apply] / [ManagedRangePartitions.rollForward] /
 * [ManagedRangePartitions.dropAgedPartitions]. "Apply" runs the table's `IF NOT EXISTS` DDL then the partition
 * delta, as the table delta will. Schema `ip6_managed_ranges` for the database tests.
 */
class managed_range_partitions {
    /** Weasel's TestClock: a clock the test moves. */
    class TestClock(var utcNow: OffsetDateTime) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = utcNow.toInstant()
    }

    private val schema = "part_ranges"

    // Mid-July so that neither edge of the window sits on a boundary
    private val july = OffsetDateTime.of(2026, 7, 15, 12, 0, 0, 0, ZoneOffset.UTC)

    @BeforeEach fun reset() = PartitionTesting.resetSchema(schema)
    @AfterEach fun drop() = PartitionTesting.dropSchema(schema)

    @Test
    fun the_window_is_a_pure_function_of_policy_and_clock() {
        val clock = TestClock(july)
        val manager = ManagedRangePartitions(RollingWindowPolicy.monthly(1, 2), clock)

        assertEquals(listOf("m202605", "m202606", "m202607", "m202608"), manager.partitions().map { it.suffix })

        clock.utcNow = july.plusMonths(1)

        assertEquals(listOf("m202606", "m202607", "m202608", "m202609"), manager.partitions().map { it.suffix })
    }

    @Test
    fun the_whole_window_is_provisioned_when_the_table_is_created() {
        val table = Table(DbObjectName(schema, "events"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("occurred_at", "timestamptz").asPrimaryKey().notNull()
        table.partitionByRange("occurred_at").usePartitionManager(ManagedRangePartitions(RollingWindowPolicy.monthly(1, 2), TestClock(july)))

        PartitionTesting.create(table)

        val partitions = PartitionTesting.partitionsOf(table.identifier)
        assertEquals(listOf("events_default", "events_m202605", "events_m202606", "events_m202607", "events_m202608"), partitions.keys.sorted())
        assertEquals("DEFAULT", partitions["events_default"])
        // The bounds are the UTC period starts, whatever the session time zone renders them as
        assertEquals(1L, net.jasperfx.weasel.testing.Db.scalarLong(
            "select count(*) from pg_inherits i join pg_class c on c.oid = i.inhrelid where c.relname = 'events_m202607' " +
                "and pg_get_expr(c.relpartbound, c.oid) = format('FOR VALUES FROM (%L) TO (%L)', ?::timestamptz, ?::timestamptz)",
            OffsetDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneOffset.UTC), OffsetDateTime.of(2026, 8, 1, 0, 0, 0, 0, ZoneOffset.UTC),
        ))
    }

    @Test
    fun declaring_static_ranges_alongside_a_manager_is_rejected() {
        val table = Table(DbObjectName(schema, "events"))
        table.addColumn("id", "uuid").asPrimaryKey()
        table.addColumn("occurred_at", "timestamptz").asPrimaryKey().notNull()

        val partitioning = table.partitionByRange("occurred_at")
            .usePartitionManager(ManagedRangePartitions(RollingWindowPolicy.monthly(1, 1)))

        assertThrows(IllegalStateException::class.java) { partitioning.addRange("twenties", 20, 29) }
    }

    // ------------------------------------------------------------------ issue #6: against a database

    private val ranges = "ip6_managed_ranges"

    private fun theDatabase(now: OffsetDateTime = july): ManagedRangeDatabase {
        PartitionTesting.resetSchema(ranges)
        return ManagedRangeDatabase(ranges, now)
    }

    /** Weasel's ApplyAllConfiguredChangesToDatabaseAsync for the events table: its DDL, then its partition delta. */
    private fun ManagedRangeDatabase.migrate() {
        applyAllConfiguredChanges()
        PartitionTesting.applyPartitionDelta(events)
    }

    private fun ManagedRangeDatabase.fetchPartitioning(): RangePartitioning = PartitionTesting.fetchPartitioning(events) as RangePartitioning

    private fun partitionTableNames(): List<String> = PartitionTesting.partitionsOf(DbObjectName(ranges, "events")).keys.sorted()

    private fun insertEvent(name: String, occurredAt: OffsetDateTime) =
        Db.exec("insert into ip6_managed_ranges.events (id, occurred_at, name) values (?, ?, ?)", UUID.randomUUID(), occurredAt, name)

    private fun countEvents() = Db.scalarLong("select count(*) from ip6_managed_ranges.events")

    @AfterEach fun dropRanges() = PartitionTesting.dropSchema(ranges)

    @Test
    fun migrating_twice_without_moving_the_clock_is_a_no_op() {
        val database = theDatabase()
        database.migrate()

        assertEquals(PartitionComparison.Kind.NONE, PartitionTesting.compare(database.events).kind)
    }

    @Test
    fun rolling_the_window_forward_is_additive_never_rebuild() {
        val database = theDatabase()
        database.migrate()

        database.clock.utcNow = july.plusMonths(1)

        val delta = PartitionTesting.compare(database.events)
        assertEquals(PartitionComparison.Kind.UPDATE, delta.kind)
        assertEquals(listOf("m202609"), delta.missing.map { (it as RangePartition).suffix })
    }

    @Test
    fun partitions_that_have_aged_out_of_the_window_are_not_drift() {
        val database = theDatabase()
        database.migrate()

        // Six months on, every partition the database holds has left the window: still only additive (weasel#401)
        database.clock.utcNow = july.plusMonths(6)

        assertEquals(PartitionComparison.Kind.UPDATE, PartitionTesting.compare(database.events).kind)
    }

    @Test
    fun rolling_forward_through_migration_preserves_the_existing_data() {
        val database = theDatabase()
        database.migrate()

        insertEvent("in-july", july)

        database.clock.utcNow = july.plusMonths(1)
        database.migrate()

        assertEquals(1L, countEvents())
        // The leading edge was added, nothing that existed was disturbed: aged partitions are retention's to drop
        assertEquals(listOf("m202605", "m202606", "m202607", "m202608", "m202609"), database.fetchPartitioning().ranges.map { it.suffix }.sorted())
    }

    @Test
    fun apply_provisions_the_window_out_of_band_and_is_idempotent() {
        val database = theDatabase()
        database.migrate()

        database.clock.utcNow = july.plusMonths(1)

        val statuses = database.partitions.apply(database)
        assertEquals(PartitionMigrationStatus.COMPLETE, statuses.single().status)

        // Again: changes nothing, throws nothing
        database.partitions.apply(database)

        assertEquals(listOf("m202606", "m202607", "m202608", "m202609"), database.fetchPartitioning().ranges.map { it.suffix }.sorted())
    }

    @Test
    fun aged_partitions_are_dropped_by_the_retention_pass() {
        val database = theDatabase()
        database.migrate()

        insertEvent("may", OffsetDateTime.of(2026, 5, 10, 0, 0, 0, 0, ZoneOffset.UTC))
        insertEvent("july", july)

        // Two months on, the floor is 2026-07-01: May and June are aged out
        database.clock.utcNow = july.plusMonths(2)

        database.partitions.dropAgedPartitions(database)

        // Retention only retires; provisioning the leading edge is rollForward's job
        assertEquals(listOf("events_default", "events_m202607", "events_m202608"), partitionTableNames())
        assertEquals(1L, countEvents())
    }

    @Test
    fun apply_rolls_the_leading_edge_forward_and_retires_the_trailing_edge_in_one_pass() {
        val database = theDatabase()
        database.migrate()

        database.clock.utcNow = july.plusMonths(2)

        database.partitions.apply(database)

        assertEquals(listOf("events_default", "events_m202607", "events_m202608", "events_m202609", "events_m202610"), partitionTableNames())
    }

    @Test
    fun two_nodes_provisioning_the_same_window_at_once_is_safe() {
        val database = theDatabase()
        database.migrate()

        // Separate managers standing in for separate nodes, racing on the same window
        val nodeA = ManagedRangeDatabase(ranges, july.plusMonths(3))
        val nodeB = ManagedRangeDatabase(ranges, july.plusMonths(3))

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val a = executor.submit<List<TablePartitionStatus>> { nodeA.partitions.rollForward(nodeA) }
            val b = executor.submit<List<TablePartitionStatus>> { nodeB.partitions.rollForward(nodeB) }
            assertEquals(PartitionMigrationStatus.COMPLETE, a.get().single().status)
            assertEquals(PartitionMigrationStatus.COMPLETE, b.get().single().status)
        }

        assertTrue(partitionTableNames().contains("events_m202611"))
    }

    @Test
    fun retention_leaves_partitions_this_policy_does_not_own_alone() {
        val database = theDatabase()
        database.migrate()

        // A hand-made archive partition far below the floor: Weasel did not name it, so it does not drop it
        Db.exec("create table ip6_managed_ranges.events_archive partition of ip6_managed_ranges.events for values from ('2019-01-01 00:00:00+00') to ('2020-01-01 00:00:00+00')")

        database.clock.utcNow = july.plusMonths(2)
        database.partitions.dropAgedPartitions(database)

        assertTrue(partitionTableNames().contains("events_archive"))
    }

    @Test
    fun the_default_partition_catches_rows_outside_the_window() {
        val database = theDatabase()
        database.migrate()

        // Without the DEFAULT overflow partition this fails with 23514
        insertEvent("far-future", OffsetDateTime.of(2030, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC))

        assertEquals(1L, Db.scalarLong("select count(*) from ip6_managed_ranges.events_default"))
    }

    @Test
    fun retention_skips_a_table_that_is_not_present_on_this_database() {
        // Never migrated here: nothing to provision or retire, and no 42P01
        val database = theDatabase()

        assertTrue(database.partitions.apply(database).isEmpty())
    }
}
