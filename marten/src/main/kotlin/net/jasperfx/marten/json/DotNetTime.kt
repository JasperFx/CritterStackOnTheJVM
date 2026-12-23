package net.jasperfx.marten.json

import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAccessor

/**
 * Dates, times, offsets and durations in the text System.Text.Json writes (#31), measured against Marten 10 through
 * the interop harness:
 *
 * | JVM type | .NET type | stored |
 * |---|---|---|
 * | `Instant` | `DateTime` (UTC) | `2026-03-04T05:06:07.12Z` |
 * | `OffsetDateTime`, `ZonedDateTime` | `DateTimeOffset` | `2026-03-04T05:06:07.123+02:00`, and `+00:00` for UTC, never `Z` |
 * | `LocalDateTime` | `DateTime` (unspecified) | `2026-03-04T05:06:00` |
 * | `LocalTime` | `TimeOnly` | `13:14:15.0160000`, or `08:30:00` |
 * | `Duration` | `TimeSpan` | `1.02:03:04.0050000`, or `00:00:30` |
 *
 * Seconds are always written. A fraction of a second in a date-time is written with the digits it needs and no
 * trailing zeros; in a time of day and a duration it is seven digits or absent, which is .NET's 100 ns tick.
 * Pure functions: no state.
 */
internal object DotNetTime {
    fun instant(value: Instant): String {
        val out = StringBuilder(30)
        appendDateTime(out, LocalDateTime.ofEpochSecond(value.epochSecond, value.nano, ZoneOffset.UTC))
        return out.append('Z').toString()
    }

    fun offsetDateTime(value: OffsetDateTime): String {
        val out = StringBuilder(35)
        appendDateTime(out, value.toLocalDateTime())
        appendOffset(out, value.offset)
        return out.toString()
    }

    fun localDateTime(value: LocalDateTime): String = StringBuilder(29).also { appendDateTime(it, value) }.toString()

    /** `HH:mm:ss`, then seven digits of fraction when there is one. .NET cannot read more than seven. */
    fun localTime(value: LocalTime): String {
        val out = StringBuilder(16)
        appendTime(out, value.hour, value.minute, value.second)
        appendTicks(out, value.nano / NANOS_PER_TICK)
        return out.toString()
    }

    /** TimeSpan's constant format: `[-][d.]hh:mm:ss[.fffffff]`. */
    fun duration(value: Duration): String {
        val magnitude = value.abs()
        val ticks = magnitude.nano / NANOS_PER_TICK
        val out = StringBuilder(26)
        if (value.isNegative && (magnitude.seconds != 0L || ticks != 0)) out.append('-')
        val days = magnitude.seconds / SECONDS_PER_DAY
        val rest = (magnitude.seconds % SECONDS_PER_DAY).toInt()
        if (days != 0L) out.append(days).append('.')
        appendTime(out, rest / 3600, rest / 60 % 60, rest % 60)
        appendTicks(out, ticks)
        return out.toString()
    }

    /**
     * A date-time with its offset. A text with no offset is read as UTC: .NET reads it in the machine's local time
     * zone, which the JVM store does not copy.
     */
    fun parseOffsetDateTime(text: String): OffsetDateTime =
        when (val parsed = parseDateTime(text)) {
            is OffsetDateTime -> parsed
            else -> (parsed as LocalDateTime).atOffset(ZoneOffset.UTC)
        }

    /** A date-time without an offset. A text that has one keeps its date and time as written, and the offset is dropped. */
    fun parseLocalDateTime(text: String): LocalDateTime =
        when (val parsed = parseDateTime(text)) {
            is OffsetDateTime -> parsed.toLocalDateTime()
            else -> parsed as LocalDateTime
        }

    private fun parseDateTime(text: String): TemporalAccessor =
        DateTimeFormatter.ISO_DATE_TIME.parseBest(text, OffsetDateTime::from, LocalDateTime::from)

    /** TimeSpan's constant format; the fraction may have one to nine digits. */
    fun parseDuration(text: String): Duration {
        var at = 0
        val negative = text.startsWith("-")
        if (negative) at = 1
        val firstColon = text.indexOf(':', at)
        if (firstColon < 0) throw malformed(text)
        val daySeparator = text.lastIndexOf('.', firstColon)
        var days = 0L
        if (daySeparator >= at) {
            days = digits(text, at, daySeparator)
            at = daySeparator + 1
        }
        val hours = digits(text, at, firstColon)
        val secondColon = text.indexOf(':', firstColon + 1)
        if (secondColon < 0) throw malformed(text)
        val minutes = digits(text, firstColon + 1, secondColon)
        val fraction = text.indexOf('.', secondColon + 1)
        val seconds = digits(text, secondColon + 1, if (fraction < 0) text.length else fraction)
        var nanos = 0L
        if (fraction >= 0) {
            val count = text.length - fraction - 1
            if (count > 9) throw malformed(text)
            nanos = digits(text, fraction + 1, text.length)
            repeat(9 - count) { nanos *= 10 }
        }
        if (hours > 23 || minutes > 59 || seconds > 59) throw malformed(text)
        val duration = Duration.ofSeconds(Math.addExact(Math.multiplyExact(days, SECONDS_PER_DAY), hours * 3600 + minutes * 60 + seconds), nanos)
        return if (negative) duration.negated() else duration
    }

    private fun digits(text: String, from: Int, to: Int): Long {
        if (to <= from || to - from > 18) throw malformed(text)
        var value = 0L
        for (i in from until to) {
            val c = text[i]
            if (c !in '0'..'9') throw malformed(text)
            value = value * 10 + (c - '0')
        }
        return value
    }

    private fun malformed(text: String): DateTimeException =
        DateTimeException("'$text' is not a duration in the form [-][d.]hh:mm:ss[.fffffff]")

    private fun appendDateTime(out: StringBuilder, value: LocalDateTime) {
        val year = value.year
        // outside 0000..9999 a year is written as ISO-8601 has it, with its sign: the JVM's alone, .NET stops at 9999
        if (year in 0..9999) pad(out, year, 4) else { out.append(if (year < 0) '-' else '+'); pad(out, Math.abs(year), 4) }
        out.append('-'); pad(out, value.monthValue, 2)
        out.append('-'); pad(out, value.dayOfMonth, 2)
        out.append('T')
        appendTime(out, value.hour, value.minute, value.second)
        val nanos = value.nano
        if (nanos != 0) {
            out.append('.')
            pad(out, nanos, 9)
            var end = out.length
            while (out[end - 1] == '0') end--
            out.setLength(end)
        }
    }

    private fun appendTime(out: StringBuilder, hour: Int, minute: Int, second: Int) {
        pad(out, hour, 2); out.append(':'); pad(out, minute, 2); out.append(':'); pad(out, second, 2)
    }

    private fun appendTicks(out: StringBuilder, ticks: Int) {
        if (ticks == 0) return
        out.append('.')
        pad(out, ticks, 7)
    }

    private fun appendOffset(out: StringBuilder, offset: ZoneOffset) {
        var seconds = offset.totalSeconds
        out.append(if (seconds < 0) '-' else '+')
        if (seconds < 0) seconds = -seconds
        pad(out, seconds / 3600, 2); out.append(':'); pad(out, seconds / 60 % 60, 2)
        // .NET offsets are whole minutes; an offset with seconds is written in full and is the JVM's alone
        if (seconds % 60 != 0) { out.append(':'); pad(out, seconds % 60, 2) }
    }

    private fun pad(out: StringBuilder, value: Int, width: Int) {
        var limit = 1
        repeat(width - 1) { limit *= 10 }
        while (limit > 1 && value < limit) { out.append('0'); limit /= 10 }
        out.append(value)
    }

    private const val NANOS_PER_TICK = 100
    private const val SECONDS_PER_DAY = 86_400L
}
