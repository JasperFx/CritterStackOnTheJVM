package critterstack.weasel.tables.partitioning

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale

/**
 * Weasel's range_partition_value_formatting: `FormatSqlValue` is [PartitionValue.of] + [PartitionValue.toSql], and
 * `NormalizePartitionValue` is [PartitionValue.normalizeLiteral]. The culture tests switch the JVM default locale.
 *
 * Deviation: a decimal or floating-point bound is written as a quoted literal (`'1.5'`, which PostgreSQL coerces to
 * the column's type) instead of bare `1.5`: [critterstack.weasel.SqlText] writes runtime values only as escaped
 * literals or longs.
 */
class range_partition_value_formatting {
    private fun sqlOf(value: Any) = PartitionValue.of(value).toSql()

    private fun withLocale(tag: String, action: () -> Unit) {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag(tag))
            action()
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun format_integer_value_unquoted() {
        assertEquals("20", sqlOf(20))
    }

    @Test
    fun format_string_value_quoted() {
        assertEquals("'a'", sqlOf("a"))
    }

    @Test
    fun format_date_time_offset_is_canonical_and_invariant() {
        assertEquals("'2026-01-01 00:00:00+00:00'", sqlOf(OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)))
        assertEquals("'2026-01-01 00:00:00.25-06:00'", sqlOf(OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 250_000_000, ZoneOffset.ofHours(-6))))
    }

    @Test
    fun format_date_time_is_canonical() {
        assertEquals("'2026-02-01 00:00:00'", sqlOf(LocalDateTime.of(2026, 2, 1, 0, 0, 0)))
    }

    @Test
    fun format_date_time_offset_does_not_depend_on_current_culture() = withLocale("de-DE") {
        assertEquals("'2026-01-01 00:00:00+00:00'", sqlOf(OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["de-DE", "sv-SE", "fi-FI", "lt-LT"])
    fun format_numeric_values_do_not_depend_on_current_culture(culture: String) = withLocale(culture) {
        assertEquals("'1.5'", sqlOf(BigDecimal("1.5")))
        assertEquals("'-1.5'", sqlOf(-1.5))
        assertEquals("-7", sqlOf(-7))
        assertEquals("-8", sqlOf(-8L))
    }

    @Test
    fun normalize_strips_quotes_for_integers() {
        assertEquals("20", PartitionValue.normalizeLiteral("20"))
        assertEquals("20", PartitionValue.normalizeLiteral("'20'"))
    }

    @Test
    fun normalize_strips_quotes_for_text() {
        assertEquals("a", PartitionValue.normalizeLiteral("'a'"))
    }

    @Test
    fun normalize_text_with_leading_dash_is_not_treated_as_a_date() {
        assertEquals("role-a", PartitionValue.normalizeLiteral("'role-a'"))
    }

    @Test
    fun normalize_timestamps_to_the_same_instant_regardless_of_rendered_offset() {
        val utc = PartitionValue.normalizeLiteral("'2026-01-01 00:00:00+00'")
        val central = PartitionValue.normalizeLiteral("'2025-12-31 18:00:00-06'")

        assertEquals(utc, central)
        assertNotEquals("2026-01-01 00:00:00+00", utc, "it really was parsed as a timestamp")
    }
}
