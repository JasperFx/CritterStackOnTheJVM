package net.jasperfx.marten.storage

import net.jasperfx.weasel.SqlText
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * A date or a time as Npgsql, and so Marten on .NET, sends it to a `date`, `timestamp`, `timestamp with time zone`
 * or `time` column, where that is not what pgJDBC sends for the same value (#42). A column both runtimes write holds
 * the same value for one document only if the JVM does what Npgsql does, so every value on its way to such a column
 * goes through here: `store`, `insert`, `update`, a bulk insert, and the SQL that fills a duplicated column from the
 * stored documents. **A query that compares such a column with a parameter must bind the parameter through the same
 * functions** (the query nodes): a comparison with 0001-01-01 bound as that date finds no row, because the rows hold
 * `-infinity`.
 *
 * Two things, each measured against Marten 10.7.0 by the interop harness (`interop/README.md`, finding 8):
 * - **.NET's two extremes are infinity.** `DateOnly.MinValue`, `DateTime.MinValue` and `DateTimeOffset.MinValue`
 *   (0001-01-01, at 00:00:00) are `-infinity`, and the three `MaxValue`s (9999-12-31, at 23:59:59.9999999) are
 *   `infinity`. Exactly those two values and no others. `DateTime.MinValue` is the default of a .NET member nobody
 *   set, so most documents a .NET store wrote hold `-infinity` in such a column. Java's own extremes
 *   (`LocalDate.MIN`, `Instant.MAX`) are not .NET's and are outside what PostgreSQL holds: they are refused.
 * - **A time is cut to microseconds toward 2000-01-01**, PostgreSQL's epoch: Npgsql divides the 100 ns ticks since
 *   then by ten, so a value after it loses its seventh digit and a value before it with a seventh digit moves up to
 *   the next microsecond. A time of day loses its seventh digit. pgJDBC rounds to the nearest microsecond instead.
 *   What is below a tick is dropped first: .NET reads no more than seven digits of a stored document's time, so the
 *   eighth and ninth digits of a Java time are in no value a .NET store writes.
 *
 * pgJDBC writes its own extremes (`LocalDate.MAX`, a date before 4713 BC, `LocalDateTime.MIN` …) as `infinity` and
 * `-infinity`, so the answer for one of .NET's extremes is the Java extreme of the same sign, and a value outside
 * PostgreSQL's range is refused here before it could be taken for one.
 */
internal object NpgsqlMoments {
    private val MIN_DATE: LocalDate = LocalDate.of(1, 1, 1)
    private val MAX_DATE: LocalDate = LocalDate.of(9999, 12, 31)
    private val MIN_TIMESTAMP: LocalDateTime = MIN_DATE.atStartOfDay()
    private val MAX_TIMESTAMP: LocalDateTime = LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999_999_900)
    private val MIN_INSTANT: Instant = MIN_TIMESTAMP.toInstant(ZoneOffset.UTC)
    private val MAX_INSTANT: Instant = MAX_TIMESTAMP.toInstant(ZoneOffset.UTC)

    /**
     * What a PostgreSQL `date` and `timestamp` hold, as far as pgJDBC sends it: from 4713 BC (the year -4712 of
     * `java.time`; pgJDBC sends an earlier day as `-infinity`) to 5874897 AD, and to 294276 AD.
     */
    private val FIRST_DATE: LocalDate = LocalDate.of(-4712, 1, 1)
    private val LAST_DATE: LocalDate = LocalDate.of(5874897, 12, 31)
    private val FIRST_TIMESTAMP: LocalDateTime = FIRST_DATE.atStartOfDay()
    private val LAST_TIMESTAMP: LocalDateTime = LocalDateTime.of(294276, 12, 31, 23, 59, 59, 999_999_000)
    private val FIRST_INSTANT: Instant = FIRST_TIMESTAMP.toInstant(ZoneOffset.UTC)
    private val LAST_INSTANT: Instant = LAST_TIMESTAMP.toInstant(ZoneOffset.UTC)

    private val EPOCH: LocalDateTime = LocalDateTime.of(2000, 1, 1, 0, 0)
    private val EPOCH_INSTANT: Instant = EPOCH.toInstant(ZoneOffset.UTC)

    /** True for an instant a `timestamp` column can hold, which says whether it can become a `LocalDateTime` at all. */
    fun inRange(value: Instant): Boolean = !value.isBefore(FIRST_INSTANT) && !value.isAfter(LAST_INSTANT)

    /** What pgJDBC is given for a `date` column, or null for a date PostgreSQL does not hold. */
    fun date(value: LocalDate): LocalDate? = when {
        value == MIN_DATE -> LocalDate.MIN
        value == MAX_DATE -> LocalDate.MAX
        value.isBefore(FIRST_DATE) || value.isAfter(LAST_DATE) -> null
        else -> value
    }

    /** What pgJDBC is given for a `timestamp without time zone` column, or null for a time PostgreSQL does not hold. */
    fun timestamp(value: LocalDateTime): LocalDateTime? = when {
        value == MIN_TIMESTAMP -> LocalDateTime.MIN
        value == MAX_TIMESTAMP -> LocalDateTime.MAX
        value.isBefore(FIRST_TIMESTAMP) || value.isAfter(LAST_TIMESTAMP) -> null
        else -> value.plusNanos(toMicrosecond(value.nano, value.isBefore(EPOCH)))
    }

    /** What pgJDBC is given for a `timestamp with time zone` column, or null for an instant PostgreSQL does not hold. */
    fun timestampTz(value: OffsetDateTime): OffsetDateTime? {
        val instant = value.toInstant()
        return when {
            instant == MIN_INSTANT -> OffsetDateTime.MIN
            instant == MAX_INSTANT -> OffsetDateTime.MAX
            !inRange(instant) -> null
            else -> value.plusNanos(toMicrosecond(value.nano, instant.isBefore(EPOCH_INSTANT)))
        }
    }

    /**
     * What Npgsql reads from a `timestamp with time zone` column, for what pgJDBC read: the reverse of
     * [timestampTz]. `-infinity` is .NET's first instant (0001-01-01) and `infinity` its last, where pgJDBC alone
     * hands back the extremes of `java.time`. A tombstone's timestamp is `-infinity` (#43).
     */
    fun instantRead(value: OffsetDateTime): Instant = when (value) {
        OffsetDateTime.MIN -> MIN_INSTANT
        OffsetDateTime.MAX -> MAX_INSTANT
        else -> value.toInstant()
    }

    /**
     * [value] as a `timestamp with time zone` column gives it back once stored: cut to microseconds, .NET's last
     * instant and any instant PostgreSQL does not hold as they are.
     */
    fun stored(value: Instant): Instant =
        if (value == MAX_INSTANT || !inRange(value)) value else value.plusNanos(toMicrosecond(value.nano, value.isBefore(EPOCH_INSTANT)))

    /** What pgJDBC is given for a `time` column: Npgsql cuts the ticks of the day to microseconds. */
    fun time(value: LocalTime): LocalTime = value.minusNanos((value.nano % 1000).toLong())

    /**
     * The nanoseconds that take a time to a whole microsecond as Npgsql takes its ticks there: down, and up to the
     * next one for a time before PostgreSQL's epoch that has a seventh digit.
     */
    private fun toMicrosecond(nano: Int, beforeEpoch: Boolean): Long {
        val below = nano % 1000
        return if (beforeEpoch && below >= 100) (1000 - below).toLong() else -below.toLong()
    }

    /** True for the value this object gives for `infinity`, false for `-infinity`, null for any other value. */
    fun infinityOf(held: Any): Boolean? = when (held) {
        LocalDate.MAX, LocalDateTime.MAX, OffsetDateTime.MAX -> true
        LocalDate.MIN, LocalDateTime.MIN, OffsetDateTime.MIN -> false
        else -> null
    }

    /** `infinity` or `-infinity` as PostgreSQL reads it in text, for an array's element; null for any other value. */
    fun infinityText(held: Any): String? = infinityOf(held)?.let { if (it) "infinity" else "-infinity" }

    /** A date or a time in the stored document's text with the digits below a microsecond taken off. */
    fun microseconds(text: String): String =
        SqlText().append("regexp_replace(").appendFragment(text).append(", '(\\.[0-9]{6})[0-9]+', '\\1')").toString()

    /**
     * [typed], a `date` read out of a stored document, with .NET's two extremes as the infinities a write gives
     * them. Built from constants and [typed], which the store wrote.
     */
    fun dateFill(typed: String): String =
        SqlText().append("CASE ").appendFragment(typed).append(" WHEN DATE '0001-01-01' THEN DATE '-infinity' WHEN DATE '9999-12-31' THEN DATE 'infinity' ELSE ")
            .appendFragment(typed).append(" END").toString()

    /**
     * [typed], a `timestamp` or a `timestamp with time zone` read out of a stored document (its text cut to
     * microseconds first, [microseconds]), as a write gives it. [text] is the stored text as it is, which tells
     * .NET's two extremes from their neighbours (0001-01-01 00:00:00 with no fraction, 9999-12-31 23:59:59 with
     * seven nines) and says whether a time before 2000 has a seventh digit, which takes it up a microsecond. Built
     * from constants and the two locators, which the store wrote.
     */
    fun timestampFill(typed: String, text: String, withTimeZone: Boolean): String {
        val type = if (withTimeZone) "TIMESTAMPTZ" else "TIMESTAMP"
        val zone = if (withTimeZone) "+00" else ""
        return SqlText().append("CASE WHEN ").appendFragment(typed).append(" = ").appendFragment(type).append(" '0001-01-01 00:00:00").appendFragment(zone)
            .append("' AND ").appendFragment(text).append(" !~ '\\.[0-9]*[1-9]' THEN ").appendFragment(type).append(" '-infinity' WHEN ")
            .appendFragment(typed).append(" = ").appendFragment(type).append(" '9999-12-31 23:59:59.999999").appendFragment(zone)
            .append("' AND ").appendFragment(text).append(" ~ '\\.9999999' THEN ").appendFragment(type).append(" 'infinity' WHEN ")
            .appendFragment(typed).append(" < ").appendFragment(type).append(" '2000-01-01 00:00:00").appendFragment(zone)
            .append("' AND ").appendFragment(text).append(" ~ '\\.[0-9]{6}[1-9]' THEN ").appendFragment(typed).append(" + INTERVAL '1 microsecond' ELSE ")
            .appendFragment(typed).append(" END").toString()
    }
}
