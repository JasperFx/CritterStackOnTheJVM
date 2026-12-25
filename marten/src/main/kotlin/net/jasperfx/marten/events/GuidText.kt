package net.jasperfx.marten.events

import java.util.UUID

/**
 * .NET's `Guid.TryParse`, for a text that Marten reads by its shape (`EventQuery.StreamId`): the same texts are a
 * Guid on both runtimes, and to the same value. `UUID.fromString` is not that: it takes groups of fewer digits, and
 * none of .NET's other forms.
 *
 * The forms are .NET's five, with white space around the text ignored and letters in either case: 32 digits (`N`),
 * the hyphenated form (`D`), that form in braces (`B`) or in parentheses (`P`), and the hexadecimal form
 * `{0x00000000,0x0000,0x0000,{0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00}}` (`X`). The oddities .NET keeps are kept
 * (measured on .NET 10): a group of the hyphenated form may begin with `+` or `0x` within its own length, the
 * hexadecimal form takes leading zeros and white space anywhere, and its second and third numbers are cut to
 * sixteen bits.
 */
internal object GuidText {
    fun tryParse(text: String): UUID? {
        val trimmed = text.trim(::isWhiteSpace)
        if (trimmed.isEmpty()) return null

        return when (trimmed[0]) {
            '(' -> enclosed(trimmed, ')')
            '{' -> if (trimmed.contains('-')) enclosed(trimmed, '}') else hexadecimal(trimmed)
            else -> if (trimmed.contains('-')) hyphenated(trimmed) else digits(trimmed)
        }
    }

    private fun enclosed(text: String, end: Char): UUID? =
        if (text.length == 38 && text[37] == end) hyphenated(text.substring(1, 37)) else null

    /** The `N` form: 32 hexadecimal digits and nothing else. */
    private fun digits(text: String): UUID? {
        if (text.length != 32) return null
        for (c in text) if (hex(c) < 0) return null
        return UUID(java.lang.Long.parseUnsignedLong(text, 0, 16, 16), java.lang.Long.parseUnsignedLong(text, 16, 32, 16))
    }

    /**
     * The `D` form. .NET reads its groups as numbers when the plain reading fails: the first four groups and the
     * first four characters of the last may begin with `+`, then `0x`, inside the group's own length; the last
     * eight characters are digits only.
     */
    private fun hyphenated(text: String): UUID? {
        if (text.length != 36 || text[8] != '-' || text[13] != '-' || text[18] != '-' || text[23] != '-') return null

        val a = number(text, 0, 8) ?: return null
        val b = number(text, 9, 13) ?: return null
        val c = number(text, 14, 18) ?: return null
        val d = number(text, 19, 23) ?: return null
        val e = number(text, 24, 28) ?: return null
        for (i in 28 until 36) if (hex(text[i]) < 0) return null
        val f = java.lang.Long.parseUnsignedLong(text, 28, 36, 16)

        return UUID((a shl 32) or (b shl 16) or c, (d shl 48) or (e shl 32) or f)
    }

    /**
     * .NET's `TryParseHex` over `text[from, to)`: an optional `+`, an optional `0x`, then hexadecimal digits; null
     * for any other character, or for more than eight digits after the leading zeros.
     */
    private fun number(text: CharSequence, from: Int, to: Int): Long? {
        var i = from
        if (i < to && text[i] == '+') i++
        if (to - i > 1 && text[i] == '0' && (text[i + 1] == 'x' || text[i + 1] == 'X')) i += 2
        while (i < to && text[i] == '0') i++
        if (to - i > 8) return null

        var value = 0L
        while (i < to) {
            val digit = hex(text[i])
            if (digit < 0) return null
            value = value * 16 + digit
            i++
        }
        return value
    }

    /**
     * The `X` form, `{0xdddddddd,0xdddd,0xdddd,{0xdd,0xdd,0xdd,0xdd,0xdd,0xdd,0xdd,0xdd}}`, as .NET reads it:
     * white space anywhere is ignored, a number may have fewer digits or leading zeros, the second and third are
     * cut to sixteen bits, and each of the last eight is a byte.
     */
    private fun hexadecimal(text: String): UUID? {
        val compact = StringBuilder(text.length)
        for (c in text) if (!isWhiteSpace(c)) compact.append(c)

        var at = 1 // past the opening brace
        val parts = LongArray(11)
        for (i in 0 until 11) {
            if (i == 3) {
                if (at >= compact.length || compact[at] != '{') return null
                at++
            }
            if (at + 1 >= compact.length || compact[at] != '0' || (compact[at + 1] != 'x' && compact[at + 1] != 'X')) return null
            at += 2

            val end = compact.indexOf(if (i == 10) "}" else ",", at)
            if (end <= at) return null
            val value = number(compact, at, end) ?: return null
            if (i >= 3 && value > 0xFF) return null
            parts[i] = value
            at = end + 1
        }
        // the brace that closed the last byte, then the one that closes the text, and nothing after it
        if (at != compact.length - 1 || compact[at] != '}') return null

        var least = 0L
        for (i in 3 until 11) least = (least shl 8) or parts[i]
        return UUID((parts[0] shl 32) or ((parts[1] and 0xFFFF) shl 16) or (parts[2] and 0xFFFF), least)
    }

    /** .NET's `char.IsWhiteSpace`: the separators of Unicode, the controls from tab to carriage return, and U+0085. */
    private fun isWhiteSpace(c: Char): Boolean = Character.isSpaceChar(c) || c in '\u0009'..'\u000d' || c == '\u0085'

    private fun hex(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }
}
