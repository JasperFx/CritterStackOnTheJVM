package net.jasperfx.sqlgate

import java.io.File
import kotlin.system.exitProcess

/**
 * Issue #1's build gate: no runtime value reaches SQL except as a bound parameter, an `Identifier`, or the named
 * `appendEscapedLiteral` escape hatch. It reads Kotlin and Java sources with a small lexer (comments, char literals,
 * `"…"` and `"""…"""` strings, Kotlin templates) and reports:
 *
 *  - QUOTED_TEMPLATE: a value spliced between quotes, `'$x'` or `\"$x\"` (Kotlin), or `'" + x` / `\"" + x` (Java):
 *    both of Marten's quoting classes, the literal one and the identifier one;
 *  - SQL_TEMPLATE: a template inside a string that reads as SQL;
 *  - SQL_CONCAT: a string that reads as SQL concatenated with a non-literal;
 *  - VARIABLE_APPEND / TEMPLATE_APPEND: in code that builds SQL (it names `CommandBuilder` or `SqlText`),
 *    `append(…)` or `appendTemplate(…)` given anything but a plain literal. Identifiers go through `appendIdentifier`, values through
 *    `appendParameter`.
 *
 * Suppress one line with a trailing comment `sql-gate: <reason>`; a whole file with an entry in the allowlist file.
 */
data class Finding(val file: String, val line: Int, val rule: String, val text: String) {
    override fun toString() = "$file:$line: $rule: ${text.trim().take(160)}"
}

internal class Literal(val start: Int, val end: Int, val content: String, val raw: Boolean, val templates: List<Int>)

object SqlInjectionGate {
    private val SQL = Regex(
        "(?i)\\b(select\\s|insert\\s+into|update\\s+\\S+\\s+set\\b|delete\\s+from|create\\s+(or\\s+replace\\s+|unique\\s+)?" +
            "(table|index|sequence|schema|function|extension|type|trigger|view|database)\\b|drop\\s+(table|index|sequence|schema|function|view|database|type)\\b|" +
            "alter\\s+(table|sequence|schema|function|index|database)\\b|truncate\\s+table|returning\\s|on\\s+conflict|nextval\\s*\\(|values\\s*\\(|" +
            "where\\s+[a-z_\"(][\\w.\"]*\\s*(=|<|>|!=|\\bin\\b|\\bis\\b|\\blike\\b)|from\\s+[a-z_\"][\\w.\"]*\\s*($|where\\b|join\\b|order\\b|group\\b|limit\\b|for\\b|as\\b|,|\\))|" +
            "join\\s+[a-z_\"][\\w.\"]*\\s+on\\b|grant\\s|revoke\\s|pg_[a-z_]+\\s*\\()"
    )
    private val SQL_FILE = Regex("CommandBuilder|SqlText|createStatement|prepareStatement|executeQuery|executeUpdate|addBatch|Db\\.exec|Db\\.scalar|RawStatement")
    private val BUILDER_FILE = Regex("\\bCommandBuilder\\b|\\bSqlText\\b")
    private val STRING_BUILDER = Regex("\\b(val|var)\\s+(\\w+)\\s*(:\\s*(java\\.lang\\.)?StringBuilder)?\\s*=\\s*(java\\.lang\\.)?StringBuilder\\(")
    private val APPEND = Regex("\\.(append|appendTemplate)\\(\\s*")

    fun scan(path: String, source: String): List<Finding> {
        val lines = source.lines()
        val lineStarts = IntArray(lines.size).also { var o = 0; for (i in lines.indices) { it[i] = o; o += lines[i].length + 1 } }
        fun lineOf(offset: Int): Int { var lo = 0; var hi = lineStarts.size - 1; while (lo < hi) { val mid = (lo + hi + 1) / 2; if (lineStarts[mid] <= offset) lo = mid else hi = mid - 1 }; return lo }
        fun suppressed(line: Int) = Regex("sql-gate:\\s*\\S").containsMatchIn(lines[line])

        val java = path.endsWith(".java")
        val literals = lex(source, kotlin = !java)
        val sqlFile = SQL_FILE.containsMatchIn(source)
        val findings = ArrayList<Finding>()
        fun report(offset: Int, rule: String) {
            val line = lineOf(offset)
            if (!suppressed(line) && findings.none { it.line == line + 1 && it.rule == rule }) findings += Finding(path, line + 1, rule, lines[line])
        }

        for (lit in literals) {
            val readsAsSql = SQL.containsMatchIn(lit.content)
            // Kotlin templates
            for (t in lit.templates) {
                // A value inside SQL quotes: a single-quoted literal wherever SQL is built, or a double-quoted
                // identifier in text that reads as SQL (double quotes elsewhere are usually JSON, bound as a value)
                val quote = openQuoteAt(lit.content, t, lit.raw)
                val quoted = (quote == '\'' && (sqlFile || readsAsSql)) || (quote == '"' && readsAsSql)
                if (quoted) report(lit.start, "QUOTED_TEMPLATE")
                else if (readsAsSql) report(lit.start, "SQL_TEMPLATE")
            }
            // Concatenation with a non-literal, on either side
            val after = source.substring(lit.end, minOf(source.length, lit.end + 40))
            val concatAfter = Regex("^\\s*\\+\\s*([^\"\\s])").find(after)?.let { true } ?: false
            val prefix = source.substring(maxOf(0, lit.start - 40), lit.start)
            val concatBefore = Regex("[\\w)\\]]\\s*\\+\\s*$").containsMatchIn(prefix) && !Regex("\"\\s*\\+\\s*$").containsMatchIn(prefix)
            if (concatAfter || concatBefore) {
                // A quote left open at the end (or closed at the start) means the value lands inside SQL quotes
                val trailingQuote = openQuoteAt(lit.content, lit.content.length, lit.raw) != null
                val leadingQuote = closesQuote(lit.content, lit.raw)
                if ((concatAfter && trailingQuote) || (concatBefore && leadingQuote)) {
                    if (sqlFile || readsAsSql) report(lit.start, "QUOTED_TEMPLATE")
                } else if (readsAsSql) {
                    report(lit.start, "SQL_CONCAT")
                }
            }
        }

        if (BUILDER_FILE.containsMatchIn(source)) {
            val literalStarts = literals.associateBy { it.start }
            // plain StringBuilders declared in this file are not SQL builders
            val stringBuilders = STRING_BUILDER.findAll(source).map { it.groupValues[2] }.toSet()
            for (m in APPEND.findAll(source)) {
                val argStart = m.range.last + 1
                if (inLiteralOrComment(literals, source, m.range.first)) continue
                val receiver = Regex("(\\w+)\\s*$").find(source.substring(maxOf(0, m.range.first - 60), m.range.first))?.groupValues?.get(1)
                if (receiver != null && receiver in stringBuilders) continue
                val c = source.getOrNull(argStart) ?: continue
                val literal = literalStarts[argStart]
                val isLiteral = literal != null || c == '\'' || c.isDigit() || c == ')'
                if (!isLiteral) report(m.range.first, "VARIABLE_APPEND")
                else if (literal != null && literal.templates.isNotEmpty()) report(m.range.first, "TEMPLATE_APPEND")
            }
        }
        return findings
    }

    /**
     * The SQL quote ('\'' or '"') open at [pos] in a literal's content, or null. Inside a normal string a SQL `"` is
     * written `\"`; inside a raw string it is a bare `"`. Templates are skipped.
     */
    internal fun openQuoteAt(content: String, pos: Int, raw: Boolean): Char? {
        var open: Char? = null
        var i = 0
        fun opens(at: Int) = at == 0 || !content[at - 1].isLetterOrDigit()
        while (i < pos && i < content.length) {
            val c = content[i]
            if (!raw && c == '\\') {
                if (content.getOrNull(i + 1) == '"') {
                    if (open == '"') open = null else if (open == null && opens(i)) open = '"'
                }
                i += 2; continue
            }
            if (c == '\'') { if (open == '\'') open = null else if (open == null && opens(i)) open = '\'' }
            else if (raw && c == '"') { if (open == '"') open = null else if (open == null && opens(i)) open = '"' }
            i++
        }
        return open
    }

    /** Whether the content closes a quote opened before it: its first SQL quote, with nothing open, is a closer. */
    private fun closesQuote(content: String, raw: Boolean): Boolean {
        val first = content.indexOfFirst { it == '\'' || it == '"' }
        if (first < 0) return false
        // an odd number of quotes of that kind means one of them pairs with a quote in the preceding literal
        val kind = content[first]
        val count = if (kind == '\'') content.count { it == '\'' } else Regex(if (raw) "\"" else "\\\\\"").findAll(content).count()
        return count % 2 == 1
    }

    private fun inLiteralOrComment(literals: List<Literal>, source: String, offset: Int): Boolean {
        if (literals.any { offset >= it.start && offset < it.end }) return true
        val lineStart = source.lastIndexOf('\n', offset) + 1
        val line = source.substring(lineStart, offset)
        return line.contains("//") || line.trimStart().startsWith("*") || line.trimStart().startsWith("/*")
    }

    /** String literals with their content (between the quotes) and the offsets of Kotlin templates in it. */
    internal fun lex(s: String, kotlin: Boolean): List<Literal> {
        val out = ArrayList<Literal>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '/' && s.getOrNull(i + 1) == '/' -> { i = s.indexOf('\n', i).let { if (it < 0) s.length else it } }
                c == '/' && s.getOrNull(i + 1) == '*' -> { i = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 } }
                c == '\'' -> { // char literal
                    var j = i + 1
                    while (j < s.length && s[j] != '\'' && s[j] != '\n') { if (s[j] == '\\') j++; j++ }
                    i = j + 1
                }
                c == '"' && s.startsWith("\"\"\"", i) -> {
                    val start = i
                    var j = i + 3
                    val templates = ArrayList<Int>()
                    while (j < s.length && !s.startsWith("\"\"\"", j)) {
                        if (kotlin && s[j] == '$') { if (s.getOrNull(j + 1) == '{') { templates += j - (start + 3); j = skipBraces(s, j + 1) ; continue } else if (s.getOrNull(j + 1)?.let { it.isLetter() || it == '_' } == true) templates += j - (start + 3) }
                        j++
                    }
                    while (j + 3 < s.length && s[j + 3] == '"') j++ // """…"""" closes on the last three
                    out += Literal(start, minOf(s.length, j + 3), s.substring(start + 3, minOf(j, s.length)), true, templates)
                    i = j + 3
                }
                c == '"' -> {
                    val start = i
                    var j = i + 1
                    val templates = ArrayList<Int>()
                    while (j < s.length && s[j] != '"' && s[j] != '\n') {
                        if (s[j] == '\\') { j += 2; continue }
                        if (kotlin && s[j] == '$') {
                            if (s.getOrNull(j + 1) == '{') { templates += j - (start + 1); j = skipBraces(s, j + 1); continue }
                            if (s.getOrNull(j + 1)?.let { it.isLetter() || it == '_' } == true) templates += j - (start + 1)
                        }
                        j++
                    }
                    out += Literal(start, minOf(s.length, j + 1), s.substring(start + 1, minOf(j, s.length)), false, templates)
                    i = j + 1
                }
                else -> i++
            }
        }
        return out
    }

    /** From the `{` of a `${…}` template to just past its matching `}`, skipping nested strings. */
    private fun skipBraces(s: String, open: Int): Int {
        var depth = 0
        var j = open
        while (j < s.length) {
            when (s[j]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return j + 1 }
                '"' -> { j++; while (j < s.length && s[j] != '"') { if (s[j] == '\\') j++; j++ } }
            }
            j++
        }
        return j
    }
}

/** `main(root, allowlist, dirs…)`: scan every .kt and .java file under the directories, exit 1 on findings. */
fun main(args: Array<String>) {
    val root = File(args[0]).canonicalFile
    val allowlist = File(args[1]).takeIf { it.exists() }?.readLines().orEmpty()
        .map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
    val files = args.drop(2).map(::File).filter { it.exists() }.flatMap { dir ->
        dir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
    }
    val findings = files.flatMap { f ->
        val rel = f.canonicalFile.relativeTo(root).invariantSeparatorsPath
        if (allowlist.any { rel == it || (it.endsWith("/") && rel.startsWith(it)) }) emptyList()
        else SqlInjectionGate.scan(rel, f.readText())
    }
    println("sqlInjectionGate: scanned ${files.size} files, ${allowlist.size} allowlisted paths")
    if (findings.isEmpty()) { println("sqlInjectionGate: no findings"); return }
    findings.forEach { System.err.println(it) }
    System.err.println(
        "sqlInjectionGate: ${findings.size} finding(s). Bind values with appendParameter / ? parameters, write names with " +
            "appendIdentifier(Identifier), and use appendEscapedLiteral only where a parameter cannot work (issue #1). " +
            "A deliberate exception takes a trailing `// sql-gate: <reason>` comment."
    )
    exitProcess(1)
}
