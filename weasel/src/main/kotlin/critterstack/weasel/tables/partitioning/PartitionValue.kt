package critterstack.weasel.tables.partitioning

import critterstack.weasel.SqlText
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField

/**
 * One partition bound value: a list partition's value or a range partition's FROM / TO. Weasel kept these as SQL
 * literal text it built by splicing the value between quotes (`FormatSqlValue`); the class Marten shipped a CVE for,
 * since partition values are tenant ids. Here a value stays a value until it is written, and is written only through
 * [SqlText.appendEscapedLiteral] (text), [SqlText.appendNumber] (integers) or a keyword (booleans). Partition bounds
 * cannot be bind parameters in DDL, so the escape hatch is the only route.
 *
 * Every value is untrusted: a tenant id, or a value read back from the registry table.
 */
sealed class PartitionValue {
    /** Write the value into partition bound DDL. */
    abstract fun write(writer: SqlText)

    /**
     * A stable, comparable form (Weasel's `NormalizePartitionValue`): an integer and the same digits as text compare
     * equal, and a timestamp compares as an instant whatever offset it was rendered in.
     */
    abstract val normalized: String

    /** The value as it is written into DDL. */
    fun toSql(): String = SqlText().also { write(it) }.toString()

    override fun equals(other: Any?): Boolean = other is PartitionValue && other.normalized == normalized
    override fun hashCode(): Int = normalized.hashCode()
    override fun toString(): String = toSql()

    /** A text value (also dates, timestamps, uuids, decimals), written as an escaped literal. */
    class Text(@JvmField val value: String) : PartitionValue() {
        override fun write(writer: SqlText) { writer.appendEscapedLiteral(value) }
        override val normalized: String get() = normalizeTimestamp(value)
    }

    /** An integer, written as a number. */
    class Integer(@JvmField val value: Long) : PartitionValue() {
        override fun write(writer: SqlText) { writer.appendNumber(value) }
        override val normalized: String get() = value.toString()
    }

    /** `true` or `false`. */
    class Bool(@JvmField val value: Boolean) : PartitionValue() {
        override fun write(writer: SqlText) { if (value) writer.append("true") else writer.append("false") }
        override val normalized: String get() = value.toString()
    }

    companion object {
        /** `yyyy-MM-dd HH:mm:ss[.FFFFFF]`: Weasel's invariant DateTime format, trailing fraction zeros dropped. */
        private val LOCAL_DATE_TIME: DateTimeFormatter = DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 6, true)
            .toFormatter()

        /** `yyyy-MM-dd HH:mm:ss[.FFFFFF]+zz:zz`: Weasel's invariant DateTimeOffset format. */
        private val OFFSET_DATE_TIME: DateTimeFormatter = DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 6, true)
            .appendOffset("+HH:MM", "+00:00")
            .toFormatter()

        /**
         * Weasel's `FormatSqlValue`, typed: integers as numbers, booleans as keywords, timestamps in an invariant
         * canonical form, anything else (text, uuids, decimals, enums) as text through `toString()`. A
         * [PartitionValue] passes through unchanged. The result does not depend on the default locale.
         */
        @JvmStatic
        fun of(value: Any): PartitionValue = when (value) {
            is PartitionValue -> value
            is Int -> Integer(value.toLong())
            is Long -> Integer(value)
            is Short -> Integer(value.toLong())
            is Byte -> Integer(value.toLong())
            is BigInteger -> if (value.bitLength() < 64) Integer(value.toLong()) else Text(value.toString())
            is Boolean -> Bool(value)
            is BigDecimal -> Text(value.toPlainString())
            is OffsetDateTime -> Text(OFFSET_DATE_TIME.format(value))
            is ZonedDateTime -> Text(OFFSET_DATE_TIME.format(value.toOffsetDateTime()))
            is Instant -> Text(OFFSET_DATE_TIME.format(value.atOffset(ZoneOffset.UTC)))
            is LocalDateTime -> Text(LOCAL_DATE_TIME.format(value))
            is LocalDate -> Text(value.toString())
            else -> Text(value.toString())
        }

        /** [of] over every value. */
        @JvmStatic
        fun all(values: Array<out Any>): List<PartitionValue> = values.map { of(it) }

        /**
         * Weasel's `NormalizePartitionValue` over a bound literal as PostgreSQL echoes it (`pg_get_expr(relpartbound)`
         * quotes every literal and renders a timestamptz in the session time zone): quotes stripped, a timestamp
         * turned into its UTC instant. For comparing declared values with read-back ones (issue #6).
         */
        @JvmStatic
        fun normalizeLiteral(raw: String?): String {
            if (raw == null) return ""
            var value = raw.trim()
            if (value.length >= 2 && value[0] == '\'' && value[value.length - 1] == '\'') value = value.substring(1, value.length - 1)
            return normalizeTimestamp(value)
        }

        private val LENIENT_TIMESTAMP: DateTimeFormatter = DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("uuuu-MM-dd")
            .optionalStart()
            .appendPattern("[ ]['T']HH:mm[:ss]")
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).optionalEnd()
            .optionalEnd()
            .optionalStart().parseLenient().appendOffset("+HH:MM:ss", "Z").parseStrict().optionalEnd()
            .parseDefaulting(ChronoField.HOUR_OF_DAY, 0)
            .parseDefaulting(ChronoField.MINUTE_OF_HOUR, 0)
            .parseDefaulting(ChronoField.SECOND_OF_MINUTE, 0)
            .parseDefaulting(ChronoField.OFFSET_SECONDS, 0)
            .toFormatter()

        private val CANONICAL_INSTANT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSSSxxx")

        /** A value that looks like a timestamp as its UTC instant; anything else unchanged. */
        internal fun normalizeTimestamp(value: String): String {
            if (!looksLikeTimestamp(value)) return value
            return try {
                val parsed = OffsetDateTime.from(LENIENT_TIMESTAMP.parse(value.trim()))
                CANONICAL_INSTANT.format(parsed.withOffsetSameInstant(ZoneOffset.UTC))
            } catch (_: Exception) {
                value
            }
        }

        /** Weasel's cheap guard: a four-digit year and then a `-`, so `20` and `role-a` are never parsed as dates. */
        private fun looksLikeTimestamp(value: String): Boolean =
            value.length >= 8 && value.indexOf('-') >= 4 &&
                value[0].isAsciiDigit() && value[1].isAsciiDigit() && value[2].isAsciiDigit() && value[3].isAsciiDigit()

        private fun Char.isAsciiDigit() = this in '0'..'9'
    }
}
