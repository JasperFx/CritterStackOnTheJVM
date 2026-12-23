package net.jasperfx.marten.json

import java.math.BigDecimal

/**
 * A `double` and a `float` as System.Text.Json writes them (#31), measured against Marten 10 through the interop
 * harness: the shortest digits that read back as the same value, no `.0` on a whole number (`3`, not `3.0`), and an
 * exponent only when the value is very large or very small, written `E+20` and `E-05`.
 *
 * PostgreSQL's `jsonb` keeps a number's digits, so `3.0` and `3` are stored differently; this is what makes a number
 * the JVM writes equal, in the `data` column, to the one Marten writes. Pure functions: no state.
 */
internal object DotNetNumbers {
    // .NET switches to an exponent when the decimal point lies beyond the digits a round trip can need
    private const val DOUBLE_ROUND_TRIP_DIGITS = 17
    private const val FLOAT_ROUND_TRIP_DIGITS = 9

    fun format(value: Double): String {
        require(!value.isNaN() && !value.isInfinite()) { nonFinite(value) }
        if (value == 0.0) return if (1.0 / value < 0) "-0" else "0"
        val magnitude = Math.abs(value)
        // Double.toString is the shortest decimal that reads back as the same double (JDK 19 and later), of at least two digits
        return render(java.lang.Double.toString(magnitude), value < 0, DOUBLE_ROUND_TRIP_DIGITS, BigDecimal(magnitude)) {
            it.toDouble() == magnitude
        }
    }

    fun format(value: Float): String {
        require(!value.isNaN() && !value.isInfinite()) { nonFinite(value) }
        if (value == 0.0f) return if (1.0f / value < 0) "-0" else "0"
        val magnitude = Math.abs(value)
        return render(java.lang.Float.toString(magnitude), value < 0, FLOAT_ROUND_TRIP_DIGITS, BigDecimal(magnitude.toDouble())) {
            it.toFloat() == magnitude
        }
    }

    private fun nonFinite(value: Number): String =
        "$value cannot be stored as JSON: NaN and the infinities are not JSON numbers, and System.Text.Json refuses them too"

    private fun render(shortest: String, negative: Boolean, roundTripDigits: Int, exact: BigDecimal, readsBack: (String) -> Boolean): String {
        val decimal = BigDecimal(shortest).stripTrailingZeros()
        var digits = decimal.unscaledValue().toString()
        // How many of the digits stand before the decimal point: 0.75 → 0, 1e15 → 16, 0.0001 → -3
        var pointAt = digits.length - decimal.scale()

        // The JDK never renders fewer than two digits (4.9E-324), .NET does (5E-324). Take one digit where one is enough.
        if (digits.length == 2) {
            val low = digits[0] - '0'
            var best: BigDecimal? = null
            for (candidate in low..low + 1) {
                val text = "${candidate}E${pointAt - 1}"
                if (!readsBack(text)) continue
                val asDecimal = BigDecimal(text)
                if (best == null || (asDecimal - exact).abs() < (best - exact).abs()) best = asDecimal
            }
            if (best != null) {
                val stripped = best.stripTrailingZeros()
                digits = stripped.unscaledValue().toString()
                pointAt = digits.length - stripped.scale()
            }
        }

        val n = digits.length
        val out = StringBuilder(n + 8)
        if (negative) out.append('-')
        if (pointAt > maxOf(n, roundTripDigits) || pointAt < -3) {
            out.append(digits[0])
            if (n > 1) out.append('.').append(digits, 1, n)
            val exponent = pointAt - 1
            out.append('E').append(if (exponent < 0) '-' else '+')
            val magnitude = Math.abs(exponent)
            if (magnitude < 10) out.append('0')
            out.append(magnitude)
        } else if (pointAt <= 0) {
            out.append("0.")
            repeat(-pointAt) { out.append('0') }
            out.append(digits)
        } else if (pointAt >= n) {
            out.append(digits)
            repeat(pointAt - n) { out.append('0') }
        } else {
            out.append(digits, 0, pointAt).append('.').append(digits, pointAt, n)
        }
        return out.toString()
    }
}
