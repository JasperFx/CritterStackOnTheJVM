package critterstack.weasel.tables.partitioning

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.temporal.ChronoUnit

/** The size of one partition in a rolling time window: Weasel.Core's `PartitionPeriod`. All in UTC. */
enum class PartitionPeriod { HOUR, DAY, WEEK, MONTH, YEAR }

/** One period of a rolling window: the half-open interval `[from, to)` (UTC) and its table suffix. */
data class TimeWindowPartition(val suffix: String, val from: OffsetDateTime, val to: OffsetDateTime)

/**
 * A rolling time-window partitioning scheme: Weasel.Core's `RollingWindowPolicy` (weasel#401). A period size, how many
 * periods to provision ahead of now and how many to retain behind it. The partition set is a pure function of the
 * policy and the clock, so a window that rolled forward differs from the database by one new partition and one aged
 * one, never a rebuild. All arithmetic in UTC.
 */
class RollingWindowPolicy @JvmOverloads constructor(
    val period: PartitionPeriod,
    val periodsAhead: Int,
    val periodsBehind: Int,
    /** The day a [PartitionPeriod.WEEK] begins on; ignored by every other period. A create-time decision. */
    val firstDayOfWeek: DayOfWeek = DayOfWeek.MONDAY,
) {
    init {
        require(periodsAhead >= 0) { "The number of periods to provision ahead cannot be negative" }
        require(periodsBehind >= 0) { "The number of periods to retain behind cannot be negative" }
    }

    companion object {
        @JvmStatic fun hourly(periodsAhead: Int, periodsBehind: Int) = RollingWindowPolicy(PartitionPeriod.HOUR, periodsAhead, periodsBehind)
        @JvmStatic fun daily(periodsAhead: Int, periodsBehind: Int) = RollingWindowPolicy(PartitionPeriod.DAY, periodsAhead, periodsBehind)
        @JvmStatic fun weekly(periodsAhead: Int, periodsBehind: Int) = RollingWindowPolicy(PartitionPeriod.WEEK, periodsAhead, periodsBehind)
        @JvmStatic fun monthly(periodsAhead: Int, periodsBehind: Int) = RollingWindowPolicy(PartitionPeriod.MONTH, periodsAhead, periodsBehind)
        @JvmStatic fun yearly(periodsAhead: Int, periodsBehind: Int) = RollingWindowPolicy(PartitionPeriod.YEAR, periodsAhead, periodsBehind)

        private val HOUR_DIGITS = DateTimeFormatter.ofPattern("uuuuMMddHH")
        private val DAY_DIGITS = DateTimeFormatter.ofPattern("uuuuMMdd")
        private val STRICT_DAY = DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT)
        private val STRICT_HOUR = DateTimeFormatter.ofPattern("uuuuMMddHH").withResolverStyle(ResolverStyle.STRICT)
    }

    /** The UTC instant the period containing [moment] begins. */
    fun startOfPeriod(moment: OffsetDateTime): OffsetDateTime {
        val utc = moment.withOffsetSameInstant(ZoneOffset.UTC)
        return when (period) {
            PartitionPeriod.HOUR -> utc.truncatedTo(ChronoUnit.HOURS)
            PartitionPeriod.DAY -> utc.truncatedTo(ChronoUnit.DAYS)
            PartitionPeriod.WEEK -> {
                val day = utc.truncatedTo(ChronoUnit.DAYS)
                val delta = (day.dayOfWeek.value - firstDayOfWeek.value + 7) % 7
                day.minusDays(delta.toLong())
            }
            PartitionPeriod.MONTH -> utc.truncatedTo(ChronoUnit.DAYS).withDayOfMonth(1)
            PartitionPeriod.YEAR -> utc.truncatedTo(ChronoUnit.DAYS).withDayOfYear(1)
        }
    }

    /** Shift a period start by whole periods (backward for a negative count). */
    fun addPeriods(periodStart: OffsetDateTime, periods: Int): OffsetDateTime = when (period) {
        PartitionPeriod.HOUR -> periodStart.plusHours(periods.toLong())
        PartitionPeriod.DAY -> periodStart.plusDays(periods.toLong())
        PartitionPeriod.WEEK -> periodStart.plusDays(7L * periods)
        PartitionPeriod.MONTH -> periodStart.plusMonths(periods.toLong())
        PartitionPeriod.YEAR -> periodStart.plusYears(periods.toLong())
    }

    /** The oldest period start still retained at [now]; a partition whose period begins before it is aged out. */
    fun retentionFloor(now: OffsetDateTime): OffsetDateTime = addPeriods(startOfPeriod(now), -periodsBehind)

    /** Every partition expected at [now], oldest first: the retained periods, the current one, the ones ahead. */
    fun window(now: OffsetDateTime): List<TimeWindowPartition> {
        val current = startOfPeriod(now)
        return (-periodsBehind..periodsAhead).map { i ->
            val from = addPeriods(current, i)
            TimeWindowPartition(suffixFor(from), from, addPeriods(current, i + 1))
        }
    }

    /**
     * The suffix of the period containing [moment]: a period letter and the zero-padded period start, `y2026`,
     * `m202607`, `w20260727`, `d20260730`, `h2026073014`. Lexically sortable, and read back by [tryParseSuffix].
     */
    fun suffixFor(moment: OffsetDateTime): String {
        val start = startOfPeriod(moment)
        return when (period) {
            PartitionPeriod.HOUR -> "h" + HOUR_DIGITS.format(start)
            PartitionPeriod.DAY -> "d" + DAY_DIGITS.format(start)
            PartitionPeriod.WEEK -> "w" + DAY_DIGITS.format(start)
            PartitionPeriod.MONTH -> "m" + DAY_DIGITS.format(start).substring(0, 6)
            PartitionPeriod.YEAR -> "y" + DAY_DIGITS.format(start).substring(0, 4)
        }
    }

    /**
     * The period start a suffix encodes, or null for a suffix this policy did not produce: another period size, a
     * hand-created partition, or a date that is not a period start here. Callers leave those partitions alone.
     */
    fun tryParseSuffix(suffix: String?): OffsetDateTime? {
        if (suffix.isNullOrBlank()) return null
        val value = suffix.trim()
        val (prefix, digitCount) = when (period) {
            PartitionPeriod.HOUR -> 'h' to 10
            PartitionPeriod.DAY -> 'd' to 8
            PartitionPeriod.WEEK -> 'w' to 8
            PartitionPeriod.MONTH -> 'm' to 6
            PartitionPeriod.YEAR -> 'y' to 4
        }
        if (value.length != digitCount + 1 || value[0].lowercaseChar() != prefix) return null
        val digits = value.substring(1)
        if (!digits.all { it in '0'..'9' }) return null

        val candidate = try {
            when (period) {
                PartitionPeriod.HOUR -> LocalDateTime.parse(digits, STRICT_HOUR)
                PartitionPeriod.YEAR -> LocalDate.parse(digits + "0101", STRICT_DAY).atStartOfDay()
                PartitionPeriod.MONTH -> LocalDate.parse(digits + "01", STRICT_DAY).atStartOfDay()
                else -> LocalDate.parse(digits, STRICT_DAY).atStartOfDay()
            }.atOffset(ZoneOffset.UTC)
        } catch (_: DateTimeParseException) {
            return null
        }

        // A weekly suffix not on firstDayOfWeek was not produced by this policy
        return if (candidate == startOfPeriod(candidate)) candidate else null
    }

    override fun toString(): String = "$period, $periodsAhead ahead, $periodsBehind retained"
}
