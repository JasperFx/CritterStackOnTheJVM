package net.jasperfx.marten

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The working rule of #32, enforced: **a store keeps no global or static mutable state**, so that several stores can
 * run in one JVM. This scans the main sources of the modules a store is made of and fails on:
 *
 *  - Kotlin: a `var`, or a `val` holding a mutable holder (a collection, a lookup, an atomic, an array, a `ClassValue`),
 *    declared in an `object`, a `companion object`, or at the top level of a file;
 *  - Java: a `static` field that is not `final`, or a `static final` field holding one of those.
 *
 * An exception is allowed only where the state cannot differ between two stores (a cache derived from its key alone,
 * a reflective handle resolved once), and says so on the declaration: a trailing `// shared-state: <reason>`, or one on
 * the line above. This test lists them, so adding one is a visible change.
 */
class NoSharedMutableStateTests {
    private class Finding(val file: String, val line: Int, val text: String, val reason: String?) {
        override fun toString() = "$file:$line  $text"
    }

    private val modules = listOf("jasperfx", "jasperfx-kotlin", "weasel", "marten")

    private fun scan(): List<Finding> {
        val findings = ArrayList<Finding>()
        for (module in modules) {
            val root = File(module, "src/main")
            assertTrue(root.isDirectory, "run from the repository root: ${root.absolutePath}")
            root.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { file ->
                val relative = file.path.replace(File.separatorChar, '/')
                when (file.extension) {
                    "kt" -> scanKotlin(relative, file.readLines(), findings)
                    "java" -> scanJava(relative, file.readLines(), findings)
                }
            }
        }
        return findings
    }

    // ---------------------------------------------------------------- Kotlin

    private val objectDeclaration = Regex("""^\s*((private|internal|public|protected)\s+)?((companion|data)\s+)?object\b""")
    private val property = Regex("""^(@[\w.:]+(\([^)]*\))?\s+)*((private|internal|public|protected|override|lateinit|const)\s+)*(val|var)\b""")
    private val holder = Regex(
        """\b(mutable(List|Map|Set)Of|ArrayList|HashMap|LinkedHashMap|HashSet|LinkedHashSet|TreeMap|ArrayDeque|ConcurrentHashMap|ConcurrentLinkedQueue|CopyOnWriteArrayList|""" +
            """Atomic\w+|ClassLookup|KeyLookup|ClassValue|arrayOfNulls|(Int|Long|Byte|Boolean|Char|Short|Double|Float)?Array|StringBuilder|ThreadLocal)\s*[<(]""",
    )

    private fun scanKotlin(path: String, lines: List<String>, findings: MutableList<Finding>) {
        var depth = 0
        var parens = 0 // inside a parameter list (a constructor's `val` and `var` are not members of an object)
        var inRawString = false
        val objectDepths = ArrayDeque<Int>() // the brace depth INSIDE each enclosing object
        for ((index, raw) in lines.withIndex()) {
            val (code, stillRaw) = stripKotlin(raw, inRawString)
            inRawString = stillRaw
            val trimmed = code.trim()

            val memberOfObject = objectDepths.isNotEmpty() && depth == objectDepths.last()
            val topLevel = depth == 0
            if (parens == 0 && (memberOfObject || topLevel) && property.containsMatchIn(trimmed)) check(path, index, lines, trimmed, findings)
            parens = (parens + code.count { it == '(' } - code.count { it == ')' }).coerceAtLeast(0)

            if (objectDeclaration.containsMatchIn(code) && code.contains('{')) {
                val body = code.substringAfter('{')
                if (body.count { it == '{' } < body.count { it == '}' } || body.trim().endsWith("}") && body.count { it == '{' } == body.count { it == '}' } - 1) {
                    // a one-line object: its members are on this line
                    for (member in body.substringBeforeLast('}').split(';')) {
                        if (property.containsMatchIn(member.trim())) check(path, index, lines, member.trim(), findings)
                    }
                } else {
                    objectDepths.addLast(depth + 1)
                }
            }
            depth += code.count { it == '{' } - code.count { it == '}' }
            while (objectDepths.isNotEmpty() && depth < objectDepths.last()) objectDepths.removeLast()
        }
    }

    private fun check(path: String, index: Int, lines: List<String>, declaration: String, findings: MutableList<Finding>) {
        if (Regex("""\bconst\s+val\b""").containsMatchIn(declaration)) return
        val isVar = Regex("""\bvar\b""").containsMatchIn(declaration.substringBefore('='))
        val initializer = declaration.substringAfter('=', "")
        if (!isVar && !holder.containsMatchIn(initializer)) return
        findings += Finding(path, index + 1, declaration.take(140), reasonAt(lines, index))
    }

    /** [line] without comments, string literals and char literals, and whether a raw string is still open after it. */
    private fun stripKotlin(line: String, inRawString: Boolean): Pair<String, Boolean> {
        val out = StringBuilder()
        var raw = inRawString
        var i = 0
        while (i < line.length) {
            if (raw) {
                val end = line.indexOf("\"\"\"", i)
                if (end < 0) return out.toString() to true
                raw = false
                i = end + 3
                continue
            }
            val c = line[i]
            when {
                line.startsWith("\"\"\"", i) -> { raw = true; i += 3 }
                line.startsWith("//", i) -> return out.toString() to false
                c == '"' -> {
                    i++
                    while (i < line.length && line[i] != '"') { if (line[i] == '\\') i++; i++ }
                    i++
                    out.append("\"\"")
                }
                c == '\'' && i + 2 < line.length && (line[i + 2] == '\'' || (line[i + 1] == '\\' && i + 3 < line.length && line[i + 3] == '\'')) -> {
                    i += if (line[i + 1] == '\\') 4 else 3
                    out.append("' '")
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString() to raw
    }

    // ---------------------------------------------------------------- Java

    private val javaStaticField = Regex("""^\s*((public|private|protected)\s+)?(static\s+(final\s+)?|final\s+static\s+)(?!class\b|interface\b|enum\b|record\b)[\w.<>\[\]?, ]+\s+\w+\s*(=|;)""")
    private val javaHolder = Regex("""\b(Map|List|Set|Collection|Deque|Queue|ClassValue|Atomic\w+|ConcurrentHashMap|ThreadLocal|StringBuilder|ClassLookup|KeyLookup)\b\s*<|\[\]""")

    private fun scanJava(path: String, lines: List<String>, findings: MutableList<Finding>) {
        for ((index, raw) in lines.withIndex()) {
            val code = raw.substringBefore("//")
            if (!javaStaticField.containsMatchIn(code)) continue
            val isFinal = Regex("""\bfinal\b""").containsMatchIn(code.substringBefore('='))
            val declaredType = code.substringBefore('=')
            if (isFinal && !javaHolder.containsMatchIn(declaredType)) continue
            findings += Finding(path, index + 1, code.trim().take(140), reasonAt(lines, index))
        }
    }

    private fun reasonAt(lines: List<String>, index: Int): String? {
        val marker = "// shared-state:"
        val here = lines[index].substringAfter(marker, "").trim()
        if (here.isNotEmpty()) return here
        val above = if (index > 0) lines[index - 1].trim() else ""
        return if (above.startsWith(marker)) above.removePrefix(marker).trim().ifEmpty { null } else null
    }

    // ---------------------------------------------------------------- the rule

    @Test
    fun no_object_companion_or_static_holds_mutable_state_without_a_reason() {
        val unexplained = scan().filter { it.reason == null }
        assertEquals(
            emptyList<String>(), unexplained.map { it.toString() },
            "Global or static mutable state in a module a store is made of. Several stores run in one JVM (#32): keep the state on an " +
                "instance the store owns, or, where it cannot differ between stores, say why with `// shared-state: <reason>`.",
        )
    }

    @Test
    fun the_reasoned_exceptions_are_the_known_ones() {
        // Adding a line here is a decision: the state must be the same whichever store asks, and bounded
        val expected = listOf(
            "jasperfx/src/main/java/net/jasperfx/events/EventIdentity.java SOURCES",
            "jasperfx/src/main/java/net/jasperfx/events/tags/DcbTagMembers.java MEMBERS",
            "jasperfx/src/main/java/net/jasperfx/events/tags/EventTagInference.java MEMBERS",
            "jasperfx/src/main/java/net/jasperfx/internal/ClassLookup.java EMPTY",
            "jasperfx/src/main/java/net/jasperfx/internal/KeyLookup.java EMPTY",
            "jasperfx/src/main/java/net/jasperfx/projections/Evolvers.java CACHE",
            "marten/src/main/kotlin/net/jasperfx/marten/Operations.kt SQL_CACHE",
        )
        val found = scan().filter { it.reason != null }
        assertEquals(expected, found.map { it.file + " " + nameOf(it) }.sorted(), found.joinToString("\n"))
    }

    private fun nameOf(finding: Finding): String =
        if (finding.file.endsWith(".java")) Regex("""(\w+)\s*(=|;)""").find(finding.text)!!.groupValues[1]
        else Regex("""\b(?:val|var)\s+(\w+)""").find(finding.text)!!.groupValues[1]

    @Test
    fun the_scanner_sees_what_it_is_meant_to_see() {
        val kotlin = """
            object Registry {
                private val stores = HashMap<String, Any>()
                var current: Any? = null
                const val NAME = "x"
                val LIMIT = 4
                fun find(name: String): Any? { val local = ArrayList<Any>(); return local }
            }
            class Store(
                var options: Any,
                private val names: MutableList<String> = ArrayList<String>(),
            ) {
                private val checked = HashMap<String, Boolean>()
                var name = ""
                companion object { private val CACHE = ConcurrentHashMap<String, String>() }
                companion object {
                    // shared-state: derived from the key alone
                    private val SQL = KeyLookup<String, String>()
                    @Volatile private var last: Store? = null
                }
            }
            var topLevel = 1
            val TABLE = Identifier.of("{}")
        """.trimIndent().lines()
        val findings = ArrayList<Finding>()
        scanKotlin("sample.kt", kotlin, findings)
        assertEquals(listOf("stores", "current", "CACHE", "SQL", "last", "topLevel"), findings.map { nameOf(it) })
        assertEquals("derived from the key alone", findings.first { it.text.contains("SQL") }.reason)

        val java = """
            public final class Thing {
                private static final Map<String, String> CACHE = new HashMap<>();
                private static int counter;
                public static final String NAME = "x";
                private static final Object[] EMPTY = new Object[4];
                private static final VarHandle TABLE;
                private final Map<String, String> mine = new HashMap<>();
                private static int slot(int hash) { return hash; }
            }
        """.trimIndent().lines()
        val javaFindings = ArrayList<Finding>()
        scanJava("Thing.java", java, javaFindings)
        assertEquals(listOf("CACHE", "counter", "EMPTY"), javaFindings.map { nameOf(it) })
    }
}
