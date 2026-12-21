package critterstack.weasel.tables

import critterstack.weasel.Identifier
import critterstack.weasel.SqlText

/** A table-level check constraint: Weasel's `TableCheckConstraint`. [expression] is SQL written in code. */
class CheckConstraint(name: String, val expression: String) {
    init {
        require(name.isNotBlank()) { "A check constraint needs a name" }
        require(expression.isNotBlank()) { "A check constraint needs an expression" }
    }

    val name: Identifier = Identifier.of(name)

    /** `CONSTRAINT name CHECK (expression)`. */
    fun declaration(): String =
        SqlText().append("CONSTRAINT ").appendIdentifier(name).append(" CHECK (").appendFragment(expression).append(")").toString()
}
