package net.jasperfx.weasel.views

/**
 * Weasel.Core's `ViewSqlNormalizer`: a view body normalised for comparison. Outside a literal, whitespace is dropped
 * and everything upper-cased; inside a literal every character is kept (`'active'` and `'ACTIVE'` select different
 * rows). Delimited identifiers (`"…"`, `[…]`, `` `…` ``) and comments get their own branches only so an apostrophe in
 * them does not open a literal; their contents fold like any other text. A trailing `;` is dropped. Pure text.
 */
object ViewSqlNormalizer {
    @JvmStatic
    fun normalize(sql: String?): String {
        if (sql.isNullOrEmpty()) return ""
        val builder = StringBuilder(sql.length)
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            i = when {
                c == '\'' -> appendLiteral(sql, i, builder)
                c == '"' || c == '[' || c == '`' -> appendDelimitedIdentifier(sql, i, builder)
                c == '-' && i + 1 < sql.length && sql[i + 1] == '-' -> appendLineComment(sql, i, builder)
                c == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> appendBlockComment(sql, i, builder)
                else -> { appendOutsideLiteral(builder, c); i }
            }
            i++
        }
        return builder.toString().trimEnd(';')
    }

    private fun appendOutsideLiteral(builder: StringBuilder, c: Char) {
        if (!c.isWhitespace()) builder.append(c.uppercaseChar())
    }

    private fun appendLiteral(sql: String, start: Int, builder: StringBuilder): Int {
        builder.append('\'')
        var i = start + 1
        while (i < sql.length) {
            if (sql[i] == '\'') {
                if (i + 1 < sql.length && sql[i + 1] == '\'') {
                    builder.append("''")
                    i += 2
                    continue
                }
                builder.append('\'')
                return i
            }
            builder.append(sql[i])
            i++
        }
        return sql.length - 1
    }

    private fun appendDelimitedIdentifier(sql: String, start: Int, builder: StringBuilder): Int {
        val open = sql[start]
        val close = if (open == '[') ']' else open
        builder.append(open)
        var i = start + 1
        while (i < sql.length) {
            if (sql[i] == close) {
                builder.append(close)
                if (i + 1 < sql.length && sql[i + 1] == close) {
                    builder.append(close)
                    i += 2
                    continue
                }
                return i
            }
            appendOutsideLiteral(builder, sql[i])
            i++
        }
        return sql.length - 1
    }

    private fun appendLineComment(sql: String, start: Int, builder: StringBuilder): Int {
        var i = start
        while (i < sql.length && sql[i] != '\n' && sql[i] != '\r') {
            appendOutsideLiteral(builder, sql[i])
            i++
        }
        return i - 1
    }

    private fun appendBlockComment(sql: String, start: Int, builder: StringBuilder): Int {
        var i = start
        while (i < sql.length) {
            appendOutsideLiteral(builder, sql[i])
            if (i > start + 2 && sql[i] == '/' && sql[i - 1] == '*') return i
            i++
        }
        return sql.length - 1
    }
}
