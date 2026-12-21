package critterstack.weasel.tables.partitioning

import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * A rolling-window RANGE partition manager: the DDL half of Weasel's `ManagedRangePartitions` (weasel#401). Attach it
 * with `table.partitionByRange("occurred_at").usePartitionManager(ManagedRangePartitions(RollingWindowPolicy.monthly(3, 6)))`
 * and the table's DDL provisions the current window (plus the default partition).
 *
 * Not here (issue #6): `ApplyAsync` / `RollForwardAsync` / `DropAgedPartitionsAsync`, which read the existing
 * partitions out of `pg_inherits`, create the missing ones and drop the aged ones against a live database.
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

    companion object {
        /** One window period as its partition. Range bounds are already half-open, so `[from, to)` maps across. */
        @JvmStatic
        fun toRangePartition(period: TimeWindowPartition): RangePartition = RangePartition(period.suffix, period.from, period.to)
    }
}
