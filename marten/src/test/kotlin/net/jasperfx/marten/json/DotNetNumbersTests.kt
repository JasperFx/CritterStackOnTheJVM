package net.jasperfx.marten.json

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Random

/**
 * A `double` and a `float` as System.Text.Json writes them (#31). The expected texts were measured: Marten 10.6.0
 * wrote them for these values (the interop console's `serialize-matrix`, kept under `marten-10-json/`).
 */
class DotNetNumbersTests {
    @Test
    fun a_double_is_written_as_Marten_writes_it() {
        val measured = linkedMapOf(
            0.0 to "0", -0.0 to "-0", 1.0 to "1", 3.0 to "3", 0.1 to "0.1", 1.0 / 3.0 to "0.3333333333333333",
            0.75 to "0.75", 1.5 to "1.5", 3.5 to "3.5", -2.5 to "-2.5",
            // small: an exponent from the fifth decimal place on
            0.001 to "0.001", 0.00015 to "0.00015", 0.0001 to "0.0001", 0.00001 to "1E-05", 0.000015 to "1.5E-05",
            1.5e-7 to "1.5E-07", Double.MIN_VALUE to "5E-324",
            // large: an exponent once the value needs more than seventeen digits before the decimal point
            1e14 to "100000000000000", 1e15 to "1000000000000000", 1e16 to "10000000000000000", 1e17 to "1E+17",
            123456789012345678.0 to "1.2345678901234568E+17", 123456789012345680000.0 to "1.2345678901234568E+20",
            1e21 to "1E+21", 1e22 to "1E+22", 1e23 to "1E+23", Double.MAX_VALUE to "1.7976931348623157E+308",
        )
        for ((value, text) in measured) assertEquals(text, DotNetNumbers.format(value), "$value")
    }

    @Test
    fun a_float_is_written_as_Marten_writes_it() {
        val measured = linkedMapOf(
            0f to "0", 1f to "1", 0.1f to "0.1", 2.5f to "2.5", -3.5f to "-3.5",
            9999999f to "9999999", 1e7f to "10000000", 16777216f to "16777216", 123456789f to "123456790",
            1e8f to "100000000", 1e9f to "1E+09", 1e10f to "1E+10",
            0.001f to "0.001", 0.0001f to "0.0001", 1e-5f to "1E-05",
            Float.MAX_VALUE to "3.4028235E+38", Float.MIN_VALUE to "1E-45",
        )
        for ((value, text) in measured) assertEquals(text, DotNetNumbers.format(value), "$value")
    }

    @Test
    fun a_whole_number_never_takes_a_fraction() {
        for (value in listOf(1.0, 2.0, 10.0, 100.0, 1234567.0, -42.0, 9007199254740992.0)) {
            assertFalse(DotNetNumbers.format(value).contains('.'), "$value")
        }
        assertEquals("9007199254740992", DotNetNumbers.format(9007199254740992.0))
        assertEquals("-42", DotNetNumbers.format(-42f))
    }

    @Test
    fun every_double_reads_back_as_itself() {
        val random = Random(31)
        val json = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?(E[+-][0-9]{2,3})?")
        repeat(200_000) {
            val value = Double.fromBits(random.nextLong())
            if (value.isNaN() || value.isInfinite()) return@repeat
            val text = DotNetNumbers.format(value)
            assertTrue(json.matches(text), "$value was written as $text")
            assertEquals(value, text.toDouble(), "$value was written as $text")
        }
        // and the values people store: short decimals over many magnitudes
        repeat(200_000) {
            val value = random.nextInt(1_000_000) / 1000.0 * Math.pow(10.0, random.nextInt(40) - 20.0)
            assertEquals(value, DotNetNumbers.format(value).toDouble(), "$value")
        }
    }

    @Test
    fun every_float_reads_back_as_itself() {
        val random = Random(31)
        repeat(200_000) {
            val value = Float.fromBits(random.nextInt())
            if (value.isNaN() || value.isInfinite()) return@repeat
            val text = DotNetNumbers.format(value)
            assertEquals(value, text.toFloat(), "$value was written as $text")
        }
    }

    @Test
    fun the_shortest_digits_are_written() {
        // not 0.30000000000000004's neighbours, not seventeen digits where fewer read back
        assertEquals("0.30000000000000004", DotNetNumbers.format(0.1 + 0.2))
        assertEquals("0.3", DotNetNumbers.format(0.3))
        assertEquals("112.49", DotNetNumbers.format(112.49))
        assertEquals("0.3", DotNetNumbers.format(0.3f))
        assertEquals("2E-323", DotNetNumbers.format(Double.MIN_VALUE * 4))
    }

    @Test
    fun NaN_and_the_infinities_are_refused() {
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            val thrown = assertThrows(IllegalArgumentException::class.java) { DotNetNumbers.format(value) }
            assertTrue(thrown.message!!.contains("cannot be stored as JSON"), thrown.message)
        }
        for (value in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { DotNetNumbers.format(value) }
        }
    }
}
