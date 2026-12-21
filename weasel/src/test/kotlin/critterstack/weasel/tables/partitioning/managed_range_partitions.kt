package critterstack.weasel.tables.partitioning

import critterstack.weasel.DbObjectName
import critterstack.weasel.tables.Table
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Weasel's managed_range_partitions, the part that is DDL. Ported: the_window_is_a_pure_function_of_policy_and_clock,
 * declaring_static_ranges_alongside_a_manager_is_rejected, and the_whole_window_is_provisioned_when_the_table_is_created
 * (through the table's DDL, read back from `pg_inherits`). Not ported (issue #6: migration deltas, and
 * ApplyAsync / RollForwardAsync / DropAgedPartitionsAsync against a live database): every other test in the class.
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
        assertEquals(1L, critterstack.weasel.testing.Db.scalarLong(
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
}
