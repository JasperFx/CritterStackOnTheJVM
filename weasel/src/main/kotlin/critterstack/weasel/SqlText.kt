package critterstack.weasel

/**
 * SQL text built once and kept: cached statement text, and DDL. The text side of [CommandBuilder], with the same
 * rule (issue #1): [append] takes SQL written in this codebase, names go through [appendIdentifier], and the one
 * literal path is [appendEscapedLiteral]. It binds no parameters; a cached statement's `?` placeholders are bound by
 * the operation that appends it.
 */
class SqlText(capacity: Int = 128) {
    private val sb = StringBuilder(capacity)

    /** SQL text written in this codebase. Never a runtime value. */
    fun append(text: String): SqlText { sb.append(text); return this }

    fun append(c: Char): SqlText { sb.append(c); return this }

    /**
     * SQL that a developer wrote into the schema model in code: a column type, a check, default or generated
     * expression, a function body. It is SQL by contract, like [append]'s text, and never a runtime value: a value
     * goes in as [appendEscapedLiteral] (for a DEFAULT) or a parameter. Named apart from [append] so the build gate
     * can still refuse a variable handed to [append].
     */
    fun appendFragment(sql: String): SqlText { sb.append(sql); return this }

    /** A number, written as a literal (numbers cannot carry SQL). */
    fun appendNumber(value: Long): SqlText { sb.append(value); return this }

    fun appendIdentifier(identifier: Identifier): SqlText { sb.append(identifier.sql); return this }

    fun appendIdentifier(name: DbObjectName): SqlText { sb.append(name.sql); return this }

    /** As [CommandBuilder.appendEscapedLiteral]: the named escape hatch, escaped like `quote_literal`. */
    fun appendEscapedLiteral(value: String): SqlText { sb.append(SqlLiterals.quoteLiteral(value)); return this }

    fun appendLine(): SqlText { sb.append('\n'); return this }

    val length: Int get() = sb.length

    override fun toString(): String = sb.toString()
}
