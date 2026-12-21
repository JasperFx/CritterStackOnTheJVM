package critterstack.weasel.tables

import critterstack.weasel.Identifier
import critterstack.weasel.SqlText

/**
 * A table-level check constraint: Weasel's `TableCheckConstraint`. [expression] is SQL written in code. Compared
 * conservatively in a table delta: only the checks the expected table declares take part, so an actual constraint
 * the model does not know (an inline column check, a third party's) is never dropped.
 */
class CheckConstraint(name: String, val expression: String) {
    init {
        require(name.isNotBlank()) { "A check constraint needs a name" }
        require(expression.isNotBlank()) { "A check constraint needs an expression" }
    }

    val name: Identifier = Identifier.of(name)

    /** `CONSTRAINT name CHECK (expression)`. */
    fun declaration(): String =
        SqlText().append("CONSTRAINT ").appendIdentifier(name).append(" CHECK (").appendFragment(expression).append(")").toString()

    /** Same name (case-insensitively) and the same [canonicalize]d expression: Weasel's `Matches`. */
    fun matches(other: CheckConstraint): Boolean =
        name.value.equals(other.name.value, ignoreCase = true) && canonicalize(expression) == canonicalize(other.expression)

    override fun toString(): String = declaration()

    companion object {
        private val TYPE_CAST = Regex("::\"?[a-zA-Z_][a-zA-Z_ 0-9]*\"?(\\([0-9, ]*\\))?(\\[\\])?")
        private val WHITESPACE = Regex("\\s+")

        /**
         * An expression normalized for comparison with the catalog's rendering: Weasel's
         * `TableCheckConstraint.Canonicalize`. Strips a `CHECK` wrapper, `::type` casts, identifier quotes, brackets,
         * parentheses and all whitespace, then lower-cases. Only ever compared for equality.
         */
        @JvmStatic
        fun canonicalize(expression: String): String {
            var normalized = expression.trim()
            if (normalized.startsWith("CHECK", ignoreCase = true)) normalized = normalized.substring(5).trim()
            normalized = TYPE_CAST.replace(normalized, "")
            normalized = normalized.replace("\"", "").replace("[", "").replace("]", "").replace("(", "").replace(")", "")
            return WHITESPACE.replace(normalized, "").lowercase()
        }
    }
}
