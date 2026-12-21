package critterstack.weasel.tables.indexes

import critterstack.weasel.Identifier
import critterstack.weasel.schema.SchemaUtils
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.IndexMethod
import critterstack.weasel.tables.NullsSortOrder
import critterstack.weasel.tables.SortOrder
import java.util.Locale

/**
 * Reading an index back from `pg_get_indexdef` and canonicalizing index DDL for comparison: the parsing half of
 * Weasel's `IndexDefinition` (`Parse`, `getStorageParameters`, `getIncludeColumns`, `canonicizeColumn`,
 * `removeSortOrderFromExpression`, `CanonicizeCast`, `CanonicizeDdl`) and its `StringTokenizer`.
 *
 * Nothing here writes SQL that runs: the parsed index is compared, never executed (its columns are the catalog's own
 * expressions, which only ever go back through [IndexDefinition.matches]).
 */
internal object IndexDefinitionParser {
    private const val JSONB_PATH_OPS_MASK = "? jsonb_path_ops"

    private val QUOTED_OR_WHITESPACE = Regex("""('[^'\\]*(?:\\.[^'\\]*)*')|\s+""")
    private val WHITESPACE = Regex("""\s+""")
    private val OPEN_PAREN_SPACES = Regex("""\(\s+""")
    private val SPACES_CLOSE_PAREN = Regex("""\s+\)""")

    fun parse(definition: String): IndexDefinition {
        val trimmed = definition
            .replace(IndexDefinition.INDEX_CREATION_BEGIN_COMMENT, "")
            .replace(IndexDefinition.INDEX_CREATION_END_COMMENT, "")
            .trim()
            .trimEnd(';')
        val tokens = ArrayDeque(tokenize(trimmed))

        var index: IndexDefinition? = null
        var isUnique = false
        var expression = ""
        var isFullTextIndex = false

        fun current(): IndexDefinition = index ?: throw IllegalArgumentException("Not an index definition: no INDEX keyword before the clauses")

        while (tokens.isNotEmpty()) {
            val token = tokens.removeFirst()
            when (token.uppercase(Locale.ROOT)) {
                "CREATE", "CONCURRENTLY", IndexDefinition.INDEX_CREATION_BEGIN_COMMENT, IndexDefinition.INDEX_CREATION_END_COMMENT -> {}

                "INDEX" -> {
                    val name = SchemaUtils.unquote(tokens.removeFirst())
                    index = IndexDefinition(name).also {
                        it.mask = ""
                        it.isUnique = isUnique
                    }
                }

                "ON" -> {
                    // pg_get_indexdef prints "ON ONLY table" for every index on a partitioned table (weasel#869)
                    if (tokens.isNotEmpty() && tokens.first().equals("ONLY", ignoreCase = true)) tokens.removeFirst()

                    // The table name
                    tokens.removeFirst()

                    // USING is optional, btree the default. Equality, not contains: a name may contain "using"
                    if (tokens.isEmpty() || !tokens.first().equals("USING", ignoreCase = true)) {
                        tokens.addFirst("btree")
                        tokens.addFirst("USING")
                    }
                }

                "UNIQUE" -> isUnique = true

                "USING" -> {
                    val target = current()
                    val methodName = tokens.removeFirst()
                    val known = IndexMethod.entries.firstOrNull { it != IndexMethod.CUSTOM && it.sql.equals(methodName, ignoreCase = true) }
                    if (known != null) target.method = known else target.customMethod = methodName

                    val sorted = removeSortOrder(tokens.removeFirst())
                    expression = sorted.expression
                    target.sortOrder = sorted.order
                    target.nullsSortOrder = sorted.nulls

                    if (expression.contains("COLLATE", ignoreCase = true)) {
                        expression = expression.replace("collate", "COLLATE")
                        val parts = expression.split(" COLLATE ")
                        target.collation = SchemaUtils.unquote(parts[1].trimEnd(')'))
                        expression = parts[0] + ")"
                    }

                    if (expression.endsWith("jsonb_path_ops)")) {
                        target.mask = JSONB_PATH_OPS_MASK
                        expression = expression.substring(0, expression.length - JSONB_PATH_OPS_MASK.length) + ")"
                    }

                    if (expression.contains("to_tsvector")) {
                        isFullTextIndex = true
                        // The catalog adds ::regconfig and its own spacing; normalized here, the brackets by canonicizeDdl.
                        // Whitespace inside quoted text stays: to_tsvector('english', a || ' ' || b)
                        expression = QUOTED_OR_WHITESPACE.replace(expression.replace("::regconfig", "")) { it.groupValues[1] }
                    }
                }

                // The predicate is the last clause pg_get_indexdef writes: everything after WHERE
                "WHERE" -> {
                    current().predicate = tokens.joinToString(" ")
                    tokens.clear()
                }

                "WITH" -> {
                    val target = current()
                    for (parameter in storageParameters(tokens.removeFirst())) {
                        val parts = parameter.split('=', limit = 2)
                        val key = parts[0].trim()
                        val value = parts.getOrElse(1) { "" }.trim().trimStart('\'').trimEnd('\'').trim()
                        if (key.equals("fillfactor", ignoreCase = true)) target.fillFactor = value.toInt()
                        else target.storageParameters[key] = value
                    }
                }

                "INCLUDE" -> current().includeColumns = includeColumns(tokens.removeFirst())

                "TABLESPACE" -> current().tableSpace = SchemaUtils.unquote(tokens.removeFirst())

                "NULLS" -> {
                    val next = tokens.removeFirst()
                    // NULLS DISTINCT is the default: nothing to record
                    if (!next.equals("DISTINCT", ignoreCase = true)) {
                        if (!next.contains("NOT", ignoreCase = true)) {
                            throw UnsupportedOperationException("Unsupported index definition. Received 'NULLS $next'")
                        }
                        if (tokens.isEmpty() || !tokens.first().contains("DISTINCT", ignoreCase = true)) {
                            throw UnsupportedOperationException("Unsupported index definition. Received 'NULLS NOT ${tokens.firstOrNull()}'")
                        }
                        tokens.removeFirst()
                        current().nullsNotDistinct = true
                    }
                }

                else -> throw UnsupportedOperationException("NOT YET DEALING WITH $token")
            }
        }

        val result = current()
        if (isFullTextIndex) {
            result.columns = listOf(expression)
        } else {
            if (expression.startsWith('(') && expression.endsWith(')')) expression = expression.substring(1, expression.length - 1)
            result.columns = splitTopLevel(expression, ',').map { canonicizeColumn(it) }
        }
        return result
    }

    /**
     * Weasel's `StringTokenizer`: whitespace separates tokens, and a parenthesized group is one token. Deviation: a
     * single-quoted string or a double-quoted identifier is never split and its parentheses do not count, so
     * `"Order Date"` and `(data ->> 'a)b')` stay whole (Weasel's tokenizer split on the space and miscounted the
     * bracket).
     */
    internal fun tokenize(content: String): List<String> {
        val tokens = ArrayList<String>()
        val current = StringBuilder()
        var depth = 0
        var quote: Char? = null
        var i = 0
        while (i < content.length) {
            val c = content[i]
            if (quote != null) {
                current.append(c)
                if (c == quote) {
                    // A doubled quote stays inside the literal or identifier
                    if (i + 1 < content.length && content[i + 1] == quote) {
                        current.append(content[i + 1])
                        i += 2
                        continue
                    }
                    quote = null
                }
                i++
                continue
            }
            when {
                c == '\'' || c == '"' -> { quote = c; current.append(c) }
                c == '(' -> {
                    if (depth == 0 && current.isNotEmpty()) { tokens += current.toString(); current.setLength(0) }
                    depth++
                    current.append(c)
                }
                c == ')' -> {
                    current.append(c)
                    if (depth > 0) {
                        depth--
                        if (depth == 0) { tokens += current.toString(); current.setLength(0) }
                    }
                }
                c.isWhitespace() && depth == 0 -> if (current.isNotEmpty()) { tokens += current.toString(); current.setLength(0) }
                else -> current.append(c)
            }
            i++
        }
        if (current.isNotEmpty()) tokens += current.toString()
        return tokens
    }

    /** [value] split on [separator] outside parentheses and quotes. */
    internal fun splitTopLevel(value: String, separator: Char): List<String> {
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var depth = 0
        var quote: Char? = null
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (quote != null) {
                current.append(c)
                if (c == quote) {
                    if (i + 1 < value.length && value[i + 1] == quote) { current.append(c); i += 2; continue }
                    quote = null
                }
            } else when {
                c == '\'' || c == '"' -> { quote = c; current.append(c) }
                c == '(' -> { depth++; current.append(c) }
                c == ')' -> { depth--; current.append(c) }
                c == separator && depth == 0 -> { parts += current.toString(); current.setLength(0) }
                else -> current.append(c)
            }
            i++
        }
        parts += current.toString()
        return parts
    }

    /**
     * Weasel's `getStorageParameters`: `(a='x', b='it''s')` into `a='x'`, `b='it's'`. Commas inside a quoted value
     * stay; a doubled quote inside one is undoubled.
     */
    private fun storageParameters(raw: String): List<String> {
        val input = raw.trimStart('(').trimEnd(')')
        val out = ArrayList<String>()
        val builder = StringBuilder(input.length)
        var inQuotes = false
        var i = 0
        while (i < input.length) {
            val c = input[i]
            val next = if (i + 1 < input.length) input[i + 1] else '\u0000'
            when (c) {
                '\'' -> {
                    if (inQuotes) {
                        if (next == '\'') {
                            builder.append(c)
                            i += 2
                            continue
                        }
                        require(next == ',' || next == '\u0000' || next.isWhitespace()) { "Invalid storage parameters: $input" }
                        inQuotes = false
                    } else {
                        inQuotes = true
                    }
                    builder.append(c)
                }
                ',' -> if (inQuotes) builder.append(c) else {
                    out += builder.toString().trim()
                    builder.setLength(0)
                }
                else -> builder.append(c)
            }
            i++
        }
        if (builder.isNotBlank()) out += builder.toString().trim()
        return out
    }

    /** Weasel's `getIncludeColumns`, each name unquoted (the DDL quotes it again through [Identifier]). */
    private fun includeColumns(raw: String): List<String> =
        splitTopLevel(raw.trim().removePrefix("(").removeSuffix(")"), ',').map { SchemaUtils.unquote(it.trim()) }

    /** Weasel's `canonicizeColumn`: `::text` and wrapping parentheses dropped, a quoted name unquoted, casts canonical. */
    private fun canonicizeColumn(raw: String): String {
        var expression = raw.trim().replace("::text", "")
        while (expression.startsWith('(') && expression.endsWith(')')) expression = expression.substring(1, expression.length - 1)
        // A keyword or mixed-case column comes back quoted
        expression = if (SchemaUtils.isDelimited(expression)) SchemaUtils.unquote(expression) else expression.trim('"')
        return canonicizeCast(expression)
    }

    /** Weasel's `CanonicizeCast`. */
    fun canonicizeCast(column: String): String {
        val index = column.indexOf("::")
        if (index < 0) return column
        val type = column.substring(index + 2)
        val expression = column.substring(0, index).trim().trimStart('(').trimEnd(')').replace("  ", " ")
        return "CAST($expression as $type)"
    }

    class Sorted(val expression: String, val order: SortOrder, val nulls: NullsSortOrder)

    /** Weasel's `removeSortOrderFromExpression`: a trailing `ASC|DESC [NULLS FIRST|LAST]` read off the expression. */
    fun removeSortOrder(expression: String): Sorted {
        fun strip(suffix: String) = expression.substring(0, expression.length - suffix.length - 2) + ")"
        fun endsWith(suffix: String) = expression.endsWith("$suffix)", ignoreCase = true)
        fun mentions(word: String) = expression.contains(word, ignoreCase = true)
        return when {
            endsWith("DESC") -> Sorted(strip("DESC"), SortOrder.DESC, NullsSortOrder.NONE)
            endsWith("DESC NULLS FIRST") -> Sorted(strip("DESC NULLS FIRST"), SortOrder.DESC, NullsSortOrder.FIRST)
            endsWith("DESC NULLS LAST") -> Sorted(strip("DESC NULLS LAST"), SortOrder.DESC, NullsSortOrder.LAST)
            endsWith("ASC") -> Sorted(strip("ASC"), SortOrder.ASC, NullsSortOrder.NONE)
            endsWith("ASC NULLS LAST") -> Sorted(strip("ASC NULLS LAST"), SortOrder.ASC, NullsSortOrder.LAST)
            endsWith("ASC NULLS FIRST") -> Sorted(strip("ASC NULLS FIRST"), SortOrder.ASC, NullsSortOrder.FIRST)
            !mentions("ASC") && !mentions("DESC") && endsWith("NULLS FIRST") -> Sorted(strip("NULLS FIRST"), SortOrder.ASC, NullsSortOrder.FIRST)
            !mentions("ASC") && !mentions("DESC") && endsWith("NULLS LAST") -> Sorted(strip("NULLS LAST"), SortOrder.ASC, NullsSortOrder.LAST)
            else -> Sorted(expression.trim(), SortOrder.ASC, NullsSortOrder.NONE)
        }
    }

    /**
     * Weasel's `CanonicizeDdl(sql, schema)`. The schema prefix is removed both as written and as quote_ident writes
     * it (`"MixedCase".`), since both the model and `pg_get_indexdef` quote a name that needs it.
     */
    fun canonicizeDdl(sql: String, schema: String): String {
        var s = sql
            .replace("if not exists", "", ignoreCase = true)
            .replace("desc nulls first", "desc", ignoreCase = true)
            .replace("asc nulls first", "asc", ignoreCase = true)
            .replace("TABLESPACE pg_default", "", ignoreCase = true)
            .replace("public.", "", ignoreCase = true)
            .replace(Identifier.of(schema).sql + ".", "")
            .replace("$schema.", "")

        s = WHITESPACE.replace(s, " ")
        s = OPEN_PAREN_SPACES.replace(s, "(")
        s = SPACES_CLOSE_PAREN.replace(s, ")")
        return s.replace("\"\"", "\"")
            .replace("!=", "<>")
            .replace("(", "")
            .replace(")", "")
            .replace(" || ", "||")
            .replace("IS NOT NULL", "is not null")
            .replace("INDEX CONCURRENTLY", "INDEX")
            .replace("::text", "")
            .replace("::regconfig", "")
            // setweight's "char" argument: PostgreSQL renders the cast, the model never writes it (weasel#541)
            .replace("::\"char\"", "")
            .replace(" ->> ", "->>")
            .replace(" -> ", "->")
            .replace(IndexDefinition.INDEX_CREATION_BEGIN_COMMENT, "")
            .replace(IndexDefinition.INDEX_CREATION_END_COMMENT, "")
            .replace("as decimal", "as numeric")
            .replace("character varying", "varchar")
            .replace(", ", ",")
            .trim()
            .trimEnd(';')
            .lowercase(Locale.ROOT)
    }
}

/**
 * Weasel's `Canonicalization.CanonicizeSql` (Weasel.Postgresql): SQL text normalized for comparison, whitespace
 * collapsed and `!=` read as `<>`, among the function-body normalizations it carries.
 */
fun String.canonicizeSql(): String {
    var replaced = this.trim()
        .replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
        .replace("!=", "<>")
        .replace(Regex("""\s+"""), " ")
        .replace(" ;", ";")
        .replace("SECURITY INVOKER", "")
        .replace("  ", " ")
        .replace("LANGUAGE plpgsql AS \$function\$", "")
        .replace("\$\$ LANGUAGE plpgsql", "\$function\$")
        .replace("AS \$\$ DECLARE", "DECLARE")
        .replace("character varying", "varchar")
        .replace("Boolean", "boolean")
        .replace("bool,", "boolean,")
        .replace("int[]", "integer[]")
        .replace("numeric", "decimal").trimEnd(';').trimEnd()

    if (replaced.contains("PLV8", ignoreCase = true)) {
        replaced = replaced.replace("LANGUAGE plv8 IMMUTABLE STRICT AS \$function\$", "AS \$\$")
        val marker = "\$function\$"
        if (replaced.endsWith(marker)) replaced = replaced.substring(0, replaced.lastIndexOf(marker)) + "\$\$ LANGUAGE plv8 IMMUTABLE STRICT"
    }
    return replaced.replace("  ", " ").trimEnd().trimEnd(';')
}
