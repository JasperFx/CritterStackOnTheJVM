package net.jasperfx.weasel

/**
 * SQL text built once and kept: cached statement text, and DDL. The text side of [CommandBuilder], with the same
 * rule (issue #1): [append] takes SQL written in this codebase, names go through [appendIdentifier], and the one
 * literal path is [appendEscapedLiteral]. It binds no parameters; a cached statement's `?` placeholders are bound by
 * the operation that appends it.
 */
class SqlText(capacity: Int = 128) {
    private val sb = StringBuilder(capacity)

    /**
     * Do the statements written here run inside one transaction that something else opened: the `DO` block of a
     * transactional script, or a migration command the migrator wraps in `begin;` / `commit;`. Weasel decides this by
     * the writer's type (`OneTransactionWriter`, read by `PostgresqlMigrator.RunsInOneTransaction`). A delta that needs
     * a transaction block for its own statements (a `LOCK TABLE`) writes its own `begin;` / `commit;` only when this is
     * false: inside the migrator's transaction its `commit;` would end that transaction early.
     */
    var runsInOneTransaction: Boolean = false
        internal set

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

    /**
     * A name in double quotes whether it needs them or not, with any `"` in it doubled: for a statement that is
     * written as another runtime writes it (`"mt_version" = …`). It names what [appendIdentifier] names.
     */
    fun appendQuotedIdentifier(identifier: Identifier): SqlText {
        sb.append('"')
        for (c in identifier.value) {
            if (c == '"') sb.append('"')
            sb.append(c)
        }
        sb.append('"')
        return this
    }

    /** As [CommandBuilder.appendEscapedLiteral]: the named escape hatch, escaped like `quote_literal`. */
    fun appendEscapedLiteral(value: String): SqlText { sb.append(SqlLiterals.quoteLiteral(value)); return this }

    fun appendLine(): SqlText { sb.append('\n'); return this }

    val length: Int get() = sb.length

    companion object {
        /** A writer whose statements run in one transaction opened elsewhere ([runsInOneTransaction]). */
        @JvmStatic
        fun inOneTransaction(): SqlText = SqlText().also { it.runsInOneTransaction = true }
    }

    override fun toString(): String = sb.toString()
}
