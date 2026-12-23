package net.jasperfx.marten.json

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Dates, times, offsets and durations in the text System.Text.Json writes (#31). The texts marked "measured" are what
 * Marten 10.7.0 wrote for the same value (the interop console's `serialize-matrix`, kept under `marten-10-json/`).
 */
class DotNetTimeTests {
    // ---------------------------------------------------------------- written

    @Test
    fun an_instant_is_a_UTC_DateTime() {
        // measured: the fraction has the digits it needs, and the seconds are always there
        assertEquals("2026-03-04T05:06:07.12Z", DotNetTime.instant(Instant.parse("2026-03-04T05:06:07.120Z")))
        assertEquals("2026-01-01T00:00:00Z", DotNetTime.instant(Instant.parse("2026-01-01T00:00:00Z")))
        // the JVM's own: nine digits are kept
        assertEquals("2026-03-04T05:06:07.123456789Z", DotNetTime.instant(Instant.parse("2026-03-04T05:06:07.123456789Z")))
        assertEquals("0001-01-01T00:00:00Z", DotNetTime.instant(Instant.parse("0001-01-01T00:00:00Z")))
        assertEquals("1969-12-31T23:59:59.5Z", DotNetTime.instant(Instant.ofEpochMilli(-500)))
    }

    @Test
    fun an_offset_date_time_always_carries_its_offset_and_never_Z() {
        // measured
        assertEquals("2026-03-04T05:06:07.123+02:00", DotNetTime.offsetDateTime(OffsetDateTime.of(2026, 3, 4, 5, 6, 7, 123_000_000, ZoneOffset.ofHours(2))))
        assertEquals("2025-12-31T23:59:58.1234567+00:00", DotNetTime.offsetDateTime(OffsetDateTime.of(2025, 12, 31, 23, 59, 58, 123_456_700, ZoneOffset.UTC)))
        assertEquals("2026-07-01T00:00:00-05:30", DotNetTime.offsetDateTime(OffsetDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneOffset.ofHoursMinutes(-5, -30))))
    }

    @Test
    fun a_local_date_time_has_no_offset() {
        // measured
        assertEquals("2026-03-04T05:06:00", DotNetTime.localDateTime(LocalDateTime.of(2026, 3, 4, 5, 6, 0)))
        assertEquals("2026-03-04T05:06:07.000001", DotNetTime.localDateTime(LocalDateTime.of(2026, 3, 4, 5, 6, 7, 1_000)))
    }

    @Test
    fun a_time_of_day_has_seven_digits_of_fraction_or_none() {
        // measured
        assertEquals("13:14:15.0160000", DotNetTime.localTime(LocalTime.of(13, 14, 15, 16_000_000)))
        assertEquals("08:30:00", DotNetTime.localTime(LocalTime.of(8, 30, 0)))
        // .NET's tick is 100 ns: the last two digits of a JVM nanosecond are dropped
        assertEquals("01:02:03.1234567", DotNetTime.localTime(LocalTime.of(1, 2, 3, 123_456_789)))
        assertEquals("00:00:00", DotNetTime.localTime(LocalTime.of(0, 0, 0, 99)))
    }

    @Test
    fun a_duration_is_a_TimeSpan() {
        // measured
        assertEquals("1.02:03:04.0050000", DotNetTime.duration(Duration.ofDays(1).plusHours(2).plusMinutes(3).plusSeconds(4).plusMillis(5)))
        assertEquals("00:00:30", DotNetTime.duration(Duration.ofSeconds(30)))
        assertEquals("-1.00:00:00.0010000", DotNetTime.duration(Duration.ofDays(1).plusMillis(1).negated()))
        // TimeSpan's constant format
        assertEquals("00:00:00", DotNetTime.duration(Duration.ZERO))
        assertEquals("1.01:00:00", DotNetTime.duration(Duration.ofHours(25)))
        assertEquals("23:59:59.9999999", DotNetTime.duration(Duration.ofDays(1).minusNanos(100)))
        assertEquals("-00:00:00.0000001", DotNetTime.duration(Duration.ofNanos(-100)))
        assertEquals("10675199.02:48:05.4775807", DotNetTime.duration(Duration.ofSeconds(922337203685L, 477_580_700)))
        // less than a tick is nothing, and nothing has no sign
        assertEquals("00:00:00", DotNetTime.duration(Duration.ofNanos(-50)))
    }

    @Test
    fun a_year_outside_dotnets_range_is_still_ISO_8601() {
        val far = LocalDateTime.of(12345, 1, 2, 3, 4, 5)
        assertEquals("+12345-01-02T03:04:05", DotNetTime.localDateTime(far))
        assertEquals(far, DotNetTime.parseLocalDateTime(DotNetTime.localDateTime(far)))
        val before = LocalDateTime.of(-44, 3, 15, 12, 0, 0)
        assertEquals("-0044-03-15T12:00:00", DotNetTime.localDateTime(before))
        assertEquals(before, DotNetTime.parseLocalDateTime(DotNetTime.localDateTime(before)))
    }

    // ---------------------------------------------------------------- read

    @Test
    fun a_date_time_is_read_with_its_offset() {
        assertEquals(OffsetDateTime.of(2026, 3, 4, 5, 6, 7, 123_000_000, ZoneOffset.ofHours(2)), DotNetTime.parseOffsetDateTime("2026-03-04T05:06:07.123+02:00"))
        assertEquals(OffsetDateTime.of(2025, 12, 31, 23, 59, 58, 123_456_700, ZoneOffset.UTC), DotNetTime.parseOffsetDateTime("2025-12-31T23:59:58.1234567+00:00"))
        assertEquals(ZoneOffset.UTC, DotNetTime.parseOffsetDateTime("2026-03-04T05:06:07.12Z").offset)
        assertEquals(ZoneOffset.ofHoursMinutes(-5, -30), DotNetTime.parseOffsetDateTime("2026-07-01T00:00:00-05:30").offset)
    }

    @Test
    fun a_date_time_without_an_offset_is_read_as_UTC() {
        assertEquals(OffsetDateTime.of(2026, 3, 4, 5, 6, 0, 0, ZoneOffset.UTC), DotNetTime.parseOffsetDateTime("2026-03-04T05:06:00"))
    }

    @Test
    fun a_local_date_time_keeps_the_date_and_time_as_written() {
        assertEquals(LocalDateTime.of(2026, 3, 4, 5, 6, 0), DotNetTime.parseLocalDateTime("2026-03-04T05:06:00"))
        assertEquals(LocalDateTime.of(2026, 3, 4, 5, 6, 7), DotNetTime.parseLocalDateTime("2026-03-04T05:06:07+02:00"))
        assertEquals(LocalDateTime.of(2026, 3, 4, 5, 6, 7, 120_000_000), DotNetTime.parseLocalDateTime("2026-03-04T05:06:07.12Z"))
    }

    @Test
    fun a_TimeSpan_is_read() {
        val texts = listOf(
            "1.02:03:04.0050000", "00:00:30", "-1.00:00:00.0010000", "00:00:00", "1.01:00:00", "23:59:59.9999999",
            "-00:00:00.0000001", "10675199.02:48:05.4775807",
        )
        for (text in texts) assertEquals(text, DotNetTime.duration(DotNetTime.parseDuration(text)), text)
        assertEquals(Duration.ofMillis(500), DotNetTime.parseDuration("00:00:00.5"))
        assertEquals(Duration.ofNanos(123_456_789), DotNetTime.parseDuration("00:00:00.123456789"))
        assertEquals(Duration.ofHours(1), DotNetTime.parseDuration("1:00:00"))
    }

    @Test
    fun a_text_that_is_not_a_TimeSpan_is_refused() {
        for (text in listOf("", "1:2", "abc", "24:00:00", "00:60:00", "00:00:60", "00:00:00.0000000001", "1.2.3:00:00", "PT30S", "00:00:00.", "--00:00:01", "1.:00:00")) {
            assertThrows(DateTimeException::class.java, { DotNetTime.parseDuration(text) }, text)
        }
    }
}
