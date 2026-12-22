package net.jasperfx.weasel.tables.partitioning

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.time.DayOfWeek
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Weasel.Core.Tests' RollingWindowPolicyTests. `ArgumentOutOfRangeException` is [IllegalArgumentException] here. */
class RollingWindowPolicyTests {
    private val theMoment = OffsetDateTime.of(2026, 7, 30, 14, 37, 21, 0, ZoneOffset.UTC)

    private fun utc(year: Int, month: Int, day: Int, hour: Int = 0) = OffsetDateTime.of(year, month, day, hour, 0, 0, 0, ZoneOffset.UTC)

    @Test
    fun negative_periods_ahead_is_rejected() {
        assertThrows(IllegalArgumentException::class.java) { RollingWindowPolicy(PartitionPeriod.MONTH, -1, 3) }
    }

    @Test
    fun negative_periods_behind_is_rejected() {
        assertThrows(IllegalArgumentException::class.java) { RollingWindowPolicy(PartitionPeriod.MONTH, 3, -1) }
    }

    @ParameterizedTest
    @CsvSource(
        "HOUR,2026-07-30T14:00:00+00:00", "DAY,2026-07-30T00:00:00+00:00", "WEEK,2026-07-27T00:00:00+00:00",
        "MONTH,2026-07-01T00:00:00+00:00", "YEAR,2026-01-01T00:00:00+00:00",
    )
    fun start_of_period(period: PartitionPeriod, expected: String) {
        assertEquals(OffsetDateTime.parse(expected), RollingWindowPolicy(period, 1, 1).startOfPeriod(theMoment))
    }

    @Test
    fun start_of_period_converts_to_utc_first() {
        // 2026-07-30 01:30 -06:00 is 2026-07-30 07:30 UTC, so the day partition is still the 30th
        val local = OffsetDateTime.of(2026, 7, 30, 1, 30, 0, 0, ZoneOffset.ofHours(-6))
        assertEquals(utc(2026, 7, 30), RollingWindowPolicy.daily(1, 1).startOfPeriod(local))

        // ...but 2026-07-29 20:00 -06:00 is already the 30th in UTC
        val evening = OffsetDateTime.of(2026, 7, 29, 20, 0, 0, 0, ZoneOffset.ofHours(-6))
        assertEquals(utc(2026, 7, 30), RollingWindowPolicy.daily(1, 1).startOfPeriod(evening))
    }

    @Test
    fun week_honors_first_day_of_week() {
        // 2026-07-30 is a Thursday
        val sundayBased = RollingWindowPolicy(PartitionPeriod.WEEK, 1, 1, DayOfWeek.SUNDAY)
        assertEquals(utc(2026, 7, 26), sundayBased.startOfPeriod(theMoment))
    }

    @ParameterizedTest
    @CsvSource("HOUR,h2026073014", "DAY,d20260730", "WEEK,w20260727", "MONTH,m202607", "YEAR,y2026")
    fun suffix_for(period: PartitionPeriod, expected: String) {
        assertEquals(expected, RollingWindowPolicy(period, 1, 1).suffixFor(theMoment))
    }

    @ParameterizedTest
    @EnumSource(PartitionPeriod::class)
    fun suffix_round_trips(period: PartitionPeriod) {
        val policy = RollingWindowPolicy(period, 1, 1)
        val start = policy.tryParseSuffix(policy.suffixFor(theMoment))

        assertNotNull(start)
        assertEquals(policy.startOfPeriod(theMoment), start)
    }

    @Test
    fun suffixes_sort_lexically_in_chronological_order() {
        val suffixes = RollingWindowPolicy.monthly(2, 12).window(theMoment).map { it.suffix }
        assertEquals(suffixes, suffixes.sorted())
    }

    @Test
    fun will_not_parse_a_suffix_from_another_period_size() {
        assertNull(RollingWindowPolicy.monthly(1, 1).tryParseSuffix("d20260730"))
        assertNull(RollingWindowPolicy.daily(1, 1).tryParseSuffix("m202607"))
    }

    @Test
    fun will_not_parse_a_foreign_suffix() {
        val policy = RollingWindowPolicy.monthly(1, 1)

        assertNull(policy.tryParseSuffix("default"))
        assertNull(policy.tryParseSuffix("twenties"))
        assertNull(policy.tryParseSuffix(null))
        assertNull(policy.tryParseSuffix(""))
        assertNull(policy.tryParseSuffix("m20260x"))
        assertNull(policy.tryParseSuffix("m2026071"))
    }

    @Test
    fun will_not_parse_a_week_suffix_that_is_not_on_the_first_day_of_week() {
        val policy = RollingWindowPolicy.weekly(1, 1)

        // Monday-based weeks: 2026-07-27 is a Monday, 2026-07-28 is not
        assertNotNull(policy.tryParseSuffix("w20260727"))
        assertNull(policy.tryParseSuffix("w20260728"))
    }

    @Test
    fun window_covers_retained_current_and_provisioned_periods() {
        val window = RollingWindowPolicy.monthly(periodsAhead = 2, periodsBehind = 3).window(theMoment)

        assertEquals(6, window.size)
        assertEquals(listOf("m202604", "m202605", "m202606", "m202607", "m202608", "m202609"), window.map { it.suffix })
    }

    @Test
    fun window_partitions_are_contiguous_and_half_open() {
        val window = RollingWindowPolicy.monthly(2, 2).window(theMoment)

        for (i in 1 until window.size) assertEquals(window[i - 1].to, window[i].from)

        assertEquals(utc(2026, 5, 1), window.first().from)
        assertEquals(utc(2026, 10, 1), window.last().to)
    }

    @Test
    fun a_zero_retention_window_still_has_the_current_period() {
        val window = RollingWindowPolicy.daily(periodsAhead = 0, periodsBehind = 0).window(theMoment)

        assertEquals(1, window.size)
        assertEquals("d20260730", window[0].suffix)
    }

    @Test
    fun retention_floor_is_the_oldest_period_in_the_window() {
        val policy = RollingWindowPolicy.monthly(2, 3)
        assertEquals(policy.window(theMoment)[0].from, policy.retentionFloor(theMoment))
    }

    @Test
    fun rolling_the_clock_forward_one_period_adds_one_and_ages_one() {
        val policy = RollingWindowPolicy.monthly(periodsAhead = 1, periodsBehind = 2)

        val before = policy.window(theMoment).map { it.suffix }
        val after = policy.window(theMoment.plusMonths(1)).map { it.suffix }

        assertEquals(listOf("m202609"), after - before.toSet())
        assertEquals(listOf("m202605"), before - after.toSet())
    }

    @Test
    fun month_arithmetic_survives_short_months() {
        val lastDayOfJanuary = OffsetDateTime.of(2026, 1, 31, 23, 59, 59, 0, ZoneOffset.UTC)

        assertEquals(listOf("m202512", "m202601", "m202602"), RollingWindowPolicy.monthly(1, 1).window(lastDayOfJanuary).map { it.suffix })
    }
}
