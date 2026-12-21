package critterstack.weasel.views

/**
 * Weasel.Core's `ViewDefinition`: the body of a view, given the whole `CREATE VIEW … AS …` text a catalog hands back.
 * PostgreSQL's `pg_get_viewdef` returns the body already, so [View] does not call it; it is ported with its tests
 * because Weasel keeps it in Core for the providers whose catalogs return the whole statement.
 *
 * The separator is the first `AS` that is a word of its own and is not inside parentheses, skipping comments,
 * delimited identifiers (the characters in `identifierDelimiters`; `'` is always a literal) and a declared column list.
 * Pure text.
 */
object ViewDefinition {
    @JvmStatic
    fun extractBody(definition: String, identifierDelimiters: String): String {
        if (definition.isEmpty()) return definition
        var depth = 0
        var i = 0
        while (i < definition.length) {
            val skipped = skipComment(definition, i) ?: skipDelimited(definition, identifierDelimiters, i)
            if (skipped != null) {
                i = skipped
                continue
            }
            when (definition[i]) {
                '(' -> depth++
                ')' -> depth--
                else -> if (depth == 0 && isBareAsAt(definition, i)) return definition.substring(i + 2).trim()
            }
            i++
        }
        return definition
    }

    /** The index after a comment starting at [i], or null when none starts there. */
    private fun skipComment(sql: String, start: Int): Int? {
        if (start + 1 >= sql.length || (sql[start] != '-' && sql[start] != '/')) return null
        var i = start
        if (sql[i] == '-' && sql[i + 1] == '-') {
            while (i < sql.length && sql[i] != '\n') i++
            return i
        }
        if (sql[i] == '/' && sql[i + 1] == '*') {
            i += 2
            while (i + 1 < sql.length && !(sql[i] == '*' && sql[i + 1] == '/')) i++
            return minOf(i + 2, sql.length)
        }
        return null
    }

    /** The index after a literal or delimited identifier starting at [i], or null when none starts there. */
    private fun skipDelimited(sql: String, identifierDelimiters: String, start: Int): Int? {
        val opening = sql[start]
        if (opening != '\'' && !identifierDelimiters.contains(opening)) return null
        val closing = if (opening == '[') ']' else opening
        var i = start + 1
        while (i < sql.length && sql[i] != closing) i++
        return i + 1
    }

    private fun isBareAsAt(sql: String, i: Int): Boolean =
        (sql[i] == 'a' || sql[i] == 'A') &&
            i + 1 < sql.length &&
            (sql[i + 1] == 's' || sql[i + 1] == 'S') &&
            (i == 0 || !isWordCharacter(sql[i - 1])) &&
            (i + 2 >= sql.length || !isWordCharacter(sql[i + 2]))

    private fun isWordCharacter(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '@' || c == '#' || c == '$'
}
