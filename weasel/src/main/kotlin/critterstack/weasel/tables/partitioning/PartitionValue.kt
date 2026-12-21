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

        /**
         * A bound value as PostgreSQL echoes it in `pg_get_expr(relpartbound)`: a quoted literal (`'admin'`,
         * `'O''Brien'`, `E'a\\b'`) becomes the [Text] it spells, a bare integer an [Integer], `true` / `false` a [Bool],
         * anything else (`MINVALUE`, `1.5`) the [Text] of the token. Weasel's `AddPartitionWithSqlLiterals` /
         * `AddRangeWithSqlLiterals` kept the literal text; here it is read back into a value, so it compares through
         * [normalized] and is never written back as SQL it did not come from.
         */
        @JvmStatic
        fun fromSqlLiteral(raw: String): PartitionValue {
            val value = raw.trim()
            val escape = value.length >= 3 && (value[0] == 'E' || value[0] == 'e') && value[1] == '\'' && value.endsWith('\'')
            if (escape || (value.length >= 2 && value[0] == '\'' && value.endsWith('\''))) {
                val inner = value.substring(if (escape) 2 else 1, value.length - 1).replace("''", "'")
                return Text(if (escape) unescapeBackslashes(inner) else inner)
            }
            value.toLongOrNull()?.let { return Integer(it) }
            if (value.equals("true", ignoreCase = true)) return Bool(true)
            if (value.equals("false", ignoreCase = true)) return Bool(false)
            return Text(value)
        }

        private fun unescapeBackslashes(value: String): String {
            val sb = StringBuilder(value.length)
            var i = 0
            while (i < value.length) {
                val c = value[i]
                if (c == '\\' && i + 1 < value.length) {
                    sb.append(value[i + 1])
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }

        /**
         * The comma-separated literals inside the first parenthesized group of [expression] at or after [from], and
         * the index just past its closing parenthesis. Commas and parentheses inside quoted literals do not count,
         * so a tenant id holding `,` or `)` reads back whole (Weasel split the text on every comma).
         */
        internal fun parenthesizedLiterals(expression: String, from: Int = 0): Pair<List<String>, Int> {
            val open = expression.indexOf('(', from)
            require(open >= 0) { "No parenthesized partition bound in: $expression" }
            val values = ArrayList<String>()
            val current = StringBuilder()
            var depth = 0
            var inQuote = false
            var i = open
            while (i < expression.length) {
                val c = expression[i]
                if (inQuote) {
                    current.append(c)
                    if (c == '\'') {
                        if (i + 1 < expression.length && expression[i + 1] == '\'') {
                            current.append(c)
                            i += 2
                            continue
                        }
                        inQuote = false
                    }
                } else when (c) {
                    '\'' -> { inQuote = true; current.append(c) }
                    '(' -> { if (depth > 0) current.append(c); depth++ }
                    ')' -> {
                        depth--
                        if (depth == 0) {
                            if (current.isNotBlank()) values += current.toString().trim()
                            return values to i + 1
                        }
                        current.append(c)
                    }
                    ',' -> if (depth == 1) { values += current.toString().trim(); current.setLength(0) } else current.append(c)
                    else -> current.append(c)
                }
                i++
            }
            throw IllegalArgumentException("Unbalanced partition bound: $expression")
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
