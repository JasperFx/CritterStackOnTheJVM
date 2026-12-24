package net.jasperfx.marten.storage

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlLiterals

/**
 * Marten's function sources, kept as classpath resources (`net/jasperfx/marten/schema/sql/<name>.sql`) exactly as
 * Marten 10 writes them (byte for byte; a file's byte order mark is dropped when it is read), with `{name}` holes
 * where Marten's C# interpolates. The system functions are Marten's own
 * files under `Schema/SQL`; the three event functions are the string templates of Marten's `QuickAppendEventFunction`
 * and `ArchiveStreamFunction`.
 *
 * Issue #1: a hole is filled only through [SqlHoles], which takes a name as an [Identifier] (written quoted like
 * `quote_ident`), a qualified name inside a string literal (escaped like `quote_literal`), or a fragment of SQL
 * written in this codebase. No stored or runtime value has a way in.
 */
internal object SqlResources {
    private const val ROOT = "/net/jasperfx/marten/schema/sql/"

    /** The text of `<name>.sql`. Read each time: schema objects are built once per store, never on a hot path. */
    fun load(name: String): String {
        val stream = SqlResources::class.java.getResourceAsStream("$ROOT$name.sql")
            ?: throw IllegalStateException("The SQL resource $ROOT$name.sql is missing from the marten module")
        val text = stream.use { String(it.readAllBytes(), Charsets.UTF_8) }
        // Marten's mt_get_next_hi.sql starts with a byte order mark, which .NET drops when it reads the file
        return if (text.startsWith(BYTE_ORDER_MARK)) text.substring(1) else text
    }

    private const val BYTE_ORDER_MARK = "\uFEFF"

    /**
     * [template] with every `{name}` that [holes] knows replaced, in one pass: replaced text is never scanned again,
     * and braces that are not a known hole (`'{}'` in a comment) are left as they are.
     */
    fun render(template: String, holes: SqlHoles): String {
        val out = StringBuilder(template.length + 256)
        var i = 0
        while (i < template.length) {
            val c = template[i]
            if (c == '{') {
                val close = template.indexOf('}', i + 1)
                val value = if (close > i) holes.valueOf(template.substring(i + 1, close)) else null
                if (value != null) {
                    out.append(value)
                    i = close + 1
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }
}

/** The values of a template's holes. See [SqlResources]. */
internal class SqlHoles {
    private val values = HashMap<String, String>()

    /** A name: written as `quote_ident` would. */
    fun identifier(hole: String, name: Identifier): SqlHoles {
        values[hole] = name.sql
        return this
    }

    /** SQL written in this codebase: a type name, a parameter list, a predicate. Never a runtime value. */
    fun code(hole: String, sql: String): SqlHoles {
        values[hole] = sql
        return this
    }

    /** `'schema.name'`: a qualified name as the argument of `nextval` and the like, escaped as a literal. */
    fun nameLiteral(name: DbObjectName): String = SqlLiterals.quoteLiteral(name.sql)

    fun valueOf(hole: String): String? = values[hole]
}
