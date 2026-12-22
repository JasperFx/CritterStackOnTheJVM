package net.jasperfx.weasel.tables.partitioning

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.tables.Table
import java.lang.System.Logger
import java.lang.System.Logger.Level
import java.sql.Connection
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * A rolling-window RANGE partition manager: Weasel's `ManagedRangePartitions` (weasel#401). Attach it with
 * `table.partitionByRange("occurred_at").usePartitionManager(ManagedRangePartitions(RollingWindowPolicy.monthly(3, 6)))`
 * and the table's DDL provisions the current window (plus the default partition); a migration only ever adds the
 * leading edge ([RangePartitioning.createDelta]). Out of band, against a database: [apply] rolls the window forward
 * and retires aged partitions in one pass, [rollForward] and [dropAgedPartitions] do one half each. All are
 * idempotent and safe to run from several nodes at once.
 */
class ManagedRangePartitions @JvmOverloads constructor(
    val policy: RollingWindowPolicy,
    /** Resolves "now"; supply a fixed or mutable clock to roll the window deterministically in tests. */
    private val clock: Clock = Clock.systemUTC(),
) : RangePartitionManager {

    /** "Now" by this manager's clock, in UTC. */
    val utcNow: OffsetDateTime get() = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)

    /** The window expected right now, oldest period first. */
    fun currentWindow(): List<TimeWindowPartition> = policy.window(utcNow)

    override fun partitions(): List<RangePartition> = currentWindow().map { toRangePartition(it) }

    /** Every table of [database] this manager partitions: Weasel's `ResolveManagedTables`. */
    fun resolveManagedTables(database: PartitionedDatabase): List<Table> =
        database.allObjects().filterIsInstance<Table>().filter { (it.partitioning as? RangePartitioning)?.partitionManager === this }

    /** Provision the window and retire aged partitions, one pass per table: Weasel's `ApplyAsync`. */
    @JvmOverloads
    fun apply(database: PartitionedDatabase, logger: Logger = LOGGER): List<TablePartitionStatus> =
        database.openConnection().use { apply(it, database, logger, rollForward = true, dropAged = true) }

    /** Provision the window only (the DEFAULT partition first): Weasel's `RollForwardAsync`. */
    @JvmOverloads
    fun rollForward(database: PartitionedDatabase, logger: Logger = LOGGER): List<TablePartitionStatus> =
        database.openConnection().use { apply(it, database, logger, rollForward = true, dropAged = false) }

    /** Retire the partitions this policy named whose period is behind the retention floor: Weasel's `DropAgedPartitionsAsync`. */
    @JvmOverloads
    fun dropAgedPartitions(database: PartitionedDatabase, logger: Logger = LOGGER): List<TablePartitionStatus> =
        database.openConnection().use { apply(it, database, logger, rollForward = false, dropAged = true) }

    private fun apply(conn: Connection, database: PartitionedDatabase, logger: Logger, rollForward: Boolean, dropAged: Boolean): List<TablePartitionStatus> {
        // "Now" once for the whole pass, so no two tables straddle a period boundary
        val now = utcNow
        val window = policy.window(now)
        val floor = policy.retentionFloor(now)

        val statuses = ArrayList<TablePartitionStatus>()
        for (table in resolveManagedTables(database)) {
            // A parent never migrated onto this database (sharding): nothing to provision or retire (weasel#344)
            if (!PartitionSql.exists(conn, table.identifier)) {
                logger.log(Level.INFO, "Skipped managed range partitions for table {0} because it is not physically present on this database", table.identifier)
                continue
            }
            try {
                if (rollForward) rollForward(conn, table, window, logger)
                if (dropAged) dropAged(conn, table, floor, logger)
                statuses += TablePartitionStatus(table.identifier, PartitionMigrationStatus.COMPLETE)
            } catch (e: Exception) {
                logger.log(Level.ERROR, "Error managing rolling range partitions for ${table.identifier.qualifiedName}", e)
                statuses += TablePartitionStatus(table.identifier, PartitionMigrationStatus.FAILED)
            }
        }
        return statuses
    }

    private fun rollForward(conn: Connection, table: Table, window: List<TimeWindowPartition>, logger: Logger) {
        // The DEFAULT partition first, so a row outside the window is never rejected while the window lands
        executeIdempotentCreate(conn, SqlText().also { writeDefaultPartition(it, table) }.toString())

        val existing = fetchPartitionNames(conn, table).map { it.lowercase() }.toSet()
        for (period in window) {
            val partitionName = partitionTableName(table, period.suffix)
            if (partitionName.name.value.lowercase() in existing) continue
            executeIdempotentCreate(conn, SqlText().also { toRangePartition(period).writeCreateStatement(it, table) }.toString())
            logger.log(Level.INFO, "Created range partition {0} covering [{1}, {2}) on table {3}", partitionName, period.from, period.to, table.identifier)
        }
    }

    private fun dropAged(conn: Connection, table: Table, floor: OffsetDateTime, logger: Logger) {
        for (partitionName in fetchPartitionNames(conn, table)) {
            // Only partitions this policy named: a hand-made one, another period size or the DEFAULT stays
            val periodStart = policy.tryParseSuffix(suffixName(table.identifier, partitionName)) ?: continue
            if (!periodStart.isBefore(floor)) continue

            val child = DbObjectName(table.identifier.schema, Identifier.of(partitionName))
            try {
                // Not CONCURRENTLY: PostgreSQL refuses a concurrent detach beside a DEFAULT partition, which this table has
                PartitionSql.execute(conn, SqlText().append("alter table ").appendIdentifier(table.identifier).append(" detach partition ").appendIdentifier(child).toString())
            } catch (e: java.sql.SQLException) {
                // Another node got there first; the drop below is then a no-op
                if (PartitionSql.sqlState(e) != PartitionSql.UNDEFINED_TABLE) throw e
            }
            PartitionSql.execute(conn, SqlText().append("drop table if exists ").appendIdentifier(child).append(" cascade").toString())
            logger.log(Level.INFO, "Dropped aged range partition {0} (period starting {1}, retention floor {2}) from table {3}", partitionName, periodStart, floor, table.identifier)
        }
    }

    private fun fetchPartitionNames(conn: Connection, table: Table): List<String> = PartitionSql.query(
        conn,
        "select c.relname from pg_inherits i join pg_class c on c.oid = i.inhrelid join pg_class p on p.oid = i.inhparent " +
            "join pg_namespace n on n.oid = p.relnamespace where n.nspname = ? and p.relname = ?",
        table.identifier.schema.value, table.identifier.name.value,
    ) { it.getString(1) }

    /** Run a `CREATE TABLE IF NOT EXISTS`, accepting the loss of a race with another creator (42P07, 23505). */
    private fun executeIdempotentCreate(conn: Connection, sql: String) {
        try {
            PartitionSql.execute(conn, sql)
        } catch (e: java.sql.SQLException) {
            val state = PartitionSql.sqlState(e)
            if (state != PartitionSql.DUPLICATE_TABLE && state != PartitionSql.UNIQUE_VIOLATION) throw e
        }
    }

    companion object {
        /** One window period as its partition. Range bounds are already half-open, so `[from, to)` maps across. */
        @JvmStatic
        fun toRangePartition(period: TimeWindowPartition): RangePartition = RangePartition(period.suffix, period.from, period.to)

        private val LOGGER: Logger = System.getLogger(ManagedRangePartitions::class.java.name)
    }
}
