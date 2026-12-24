package net.jasperfx.weasel

/**
 * One statement an application wrote, made ready for a composite (#41): its placeholders are pgJDBC's `?`, counted
 * the way the driver counts them, so a wrong number of values is found before anything is sent.
 *
 * The text is read the way pgJDBC's own parser reads it. A string literal (an `E'…'` one with its backslashes
 * too), a quoted identifier, a dollar-quoted string and a comment are copied as written and hold no parameter. Outside
 * them:
 *
 * - **`?`** is a parameter, and `??` a literal question mark (the `jsonb` operators), as in the driver;
 * - with **another placeholder character**, that character is a parameter and every `?` is written `??`, so the
 *   `jsonb` operators need no doubling by the caller;
 * - with **named parameters**, `:name` is a parameter when the name is one of the names given, `::` is a cast, and
 *   every `?` is written `??`. A `:name` that was not given stays as written, as in Marten.
 *
 * It is one statement: a semicolon at the end is dropped and any other one outside a literal is refused, because a
 * composite's results are counted per statement. A literal, a quoted identifier or a block comment that never ends
 * is refused, and a statement that ends inside a `--` comment gets a line break, so nothing the caller wrote can
 * swallow the statement that follows it in the composite.
 *
 * Nothing here is built from a value: the text is the caller's own, and what it binds goes through the builder.
 */
class CallerSql private constructor(
    /** The statement as the driver takes it. */
    @JvmField val text: String,
    /** How many values it binds. */
    @JvmField val parameterCount: Int,
    private val names: Array<String>?,
) {
    /** For named parameters: the name the placeholder at [index] (0-based) stands for. */
    fun nameAt(index: Int): String = (names ?: throw IllegalStateException("This statement has no named parameters"))[index]

    /** Marten's check, made before anything is sent: [given] values for [parameterCount] placeholders. */
    fun requireValues(given: Int) {
        if (given != parameterCount) throw IllegalArgumentException(
            "Wrong number of supplied parameters: the SQL has $parameterCount placeholder(s) and $given value(s) were given")
    }

    override fun toString(): String = text

    companion object {
        /** [sql] with `?` placeholders. */
        @JvmStatic
        fun positional(sql: String): CallerSql = scan(sql, '?', null)

        /** [sql] with [placeholder] where a value goes. */
        @JvmStatic
        fun positional(sql: String, placeholder: Char): CallerSql = scan(sql, placeholder, null)

        /** [sql] with `:name` where the value of one of [names] goes. A name may be used more than once. */
        @JvmStatic
        fun named(sql: String, names: Set<String>): CallerSql = scan(sql, '?', names)

        private fun scan(sql: String, placeholder: Char, names: Set<String>?): CallerSql {
            val n = sql.length
            var out: StringBuilder? = null
            var copied = 0
            var count = 0
            var used: ArrayList<String>? = null
            var end = n
            var inLineComment = false
            var i = 0
            while (i < n) {
                val c = sql[i]
                inLineComment = false
                if (c == '\'') {
                    i = closing(sql, singleQuoteEnd(sql, i), "A string literal") + 1
                } else if (c == '"') {
                    i = closing(sql, sql.indexOf('"', i + 1), "A quoted identifier") + 1
                } else if (c == '-' && i + 1 < n && sql[i + 1] == '-') {
                    while (i < n && sql[i] != '\n' && sql[i] != '\r') i++
                    inLineComment = i >= n
                } else if (c == '/' && i + 1 < n && sql[i + 1] == '*') {
                    i = blockCommentEnd(sql, i)
                } else if (c == '$' && dollarTagEnd(sql, i) > 0) {
                    val tagEnd = dollarTagEnd(sql, i)
                    val tag = sql.substring(i, tagEnd + 1)
                    val close = sql.indexOf(tag, tagEnd + 1)
                    if (close < 0) throw IllegalArgumentException("A dollar-quoted string in the SQL never ends: $sql")
                    i = close + tag.length
                } else if (c == ';') {
                    if (!onlyWhitespaceFrom(sql, i + 1)) throw IllegalArgumentException(
                        "You must specify one SQL statement at a time, because a session sends its work as one batch. This holds more than one: $sql")
                    end = i
                    break
                } else if (names != null && c == ':') {
                    if (i + 1 < n && sql[i + 1] == ':') {
                        i += 2
                    } else if (i + 1 < n && isNameStart(sql[i + 1])) {
                        var nameEnd = i + 2
                        while (nameEnd < n && isNameChar(sql[nameEnd])) nameEnd++
                        val name = sql.substring(i + 1, nameEnd)
                        if (name in names) {
                            val b = out ?: StringBuilder(n + 8).also { out = it }
                            b.append(sql, copied, i).append('?')
                            copied = nameEnd
                            (used ?: ArrayList<String>().also { used = it }).add(name)
                            count++
                        }
                        i = nameEnd
                    } else {
                        i++
                    }
                } else if (names == null && c == placeholder) {
                    if (placeholder == '?') {
                        if (i + 1 < n && sql[i + 1] == '?') { i += 2; continue } // the driver's literal question mark
                        count++
                    } else {
                        val b = out ?: StringBuilder(n + 8).also { out = it }
                        b.append(sql, copied, i).append('?')
                        copied = i + 1
                        count++
                    }
                    i++
                } else if (c == '?') {
                    // a jsonb operator in a statement whose values go elsewhere: the driver takes ?? for one ?
                    val b = out ?: StringBuilder(n + 8).also { out = it }
                    b.append(sql, copied, i).append("??")
                    copied = i + 1
                    i++
                } else {
                    i++
                }
            }
            val built = out
            var text = if (built == null) (if (end == n) sql else sql.substring(0, end)) else built.append(sql, copied, end).toString()
            if (inLineComment) text += "\n"
            if (text.isBlank()) throw IllegalArgumentException("The SQL is empty")
            return CallerSql(text, count, used?.toTypedArray())
        }

        private fun closing(sql: String, index: Int, what: String): Int {
            if (index < 0) throw IllegalArgumentException("$what in the SQL never ends: $sql")
            return index
        }

        /** The index of the quote that closes the literal opened at [start], or -1. pgJDBC's `parseSingleQuotes`. */
        private fun singleQuoteEnd(sql: String, start: Int): Int {
            val escapes = start >= 2 && (sql[start - 1] == 'e' || sql[start - 1] == 'E') && !isNameChar(sql[start - 2])
            var i = start + 1
            while (i < sql.length) {
                val c = sql[i]
                if (escapes && c == '\\') i++ else if (c == '\'') return i
                i++
            }
            return -1
        }

        /** The index after the block comment opened at [start]; comments nest. */
        private fun blockCommentEnd(sql: String, start: Int): Int {
            var depth = 1
            var i = start + 2
            while (i + 1 < sql.length) {
                if (sql[i] == '/' && sql[i + 1] == '*') { depth++; i += 2 }
                else if (sql[i] == '*' && sql[i + 1] == '/') { depth--; i += 2; if (depth == 0) return i }
                else i++
            }
            throw IllegalArgumentException("A block comment in the SQL never ends: $sql")
        }

        /** The index of the `$` that ends the tag opened at [start], or -1 when [start] opens no dollar quote. */
        private fun dollarTagEnd(sql: String, start: Int): Int {
            if (start + 1 >= sql.length || (start > 0 && isNameChar(sql[start - 1]))) return -1
            if (sql[start + 1] == '$') return start + 1
            if (!isNameStart(sql[start + 1])) return -1
            var i = start + 2
            while (i < sql.length) {
                if (sql[i] == '$') return i
                if (!isNameChar(sql[i])) return -1
                i++
            }
            return -1
        }

        private fun onlyWhitespaceFrom(sql: String, start: Int): Boolean {
            for (i in start until sql.length) if (!sql[i].isWhitespace()) return false
            return true
        }

        private fun isNameStart(c: Char): Boolean = c.isLetter() || c == '_'
        private fun isNameChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'
    }
}
