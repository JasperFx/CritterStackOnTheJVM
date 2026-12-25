package net.jasperfx.marten.query

/**
 * The text of a JSONPath, as Marten's `JsonPathExistsFilter` and `CollectionIsNotEmpty` write one. It is not SQL: it
 * reaches a statement as one escaped literal, whole, so nothing in it can end the literal. What it is made of is
 * written here and nowhere else: the operators, stored member names that need no quoting ([member] refuses any
 * other), and the names of its variables (`$val1`), whose values are bound in the `jsonb` parameter beside it.
 */
internal class JsonPathText {
    private val text = StringBuilder()

    /** JSONPath syntax written in this codebase: `$.`, `[*] ? (`, ` && `. */
    fun syntax(code: String): JsonPathText {
        text.append(code)
        return this
    }

    /** The stored names of [member], joined by dots. */
    fun member(member: QueryMember): JsonPathText {
        text.append(storedPath(member))
        return this
    }

    /** A comparison operator of SQL as a JSONPath writes it: `=` is `==`. */
    fun operator(op: String): JsonPathText {
        text.append(when (op) {
            "=" -> "=="
            "!=", ">", ">=", "<", "<=" -> op
            else -> throw IllegalArgumentException("Not a comparison a JSONPath has")
        })
        return this
    }

    /** The variable a value is bound under: `$val1` for 1. */
    fun variable(number: Int): JsonPathText {
        text.append("\$val").append(number)
        return this
    }

    override fun toString(): String = text.toString()

    companion object {
        /** The name the value [number] of a path is bound under, in the parameter: `val1`. */
        fun variableName(number: Int): String = "val$number"

        /**
         * The member's stored names as a JSONPath writes them. Marten writes the names as they are; a name a
         * JSONPath would need quoted is refused here, since nobody measured what Marten makes of one.
         */
        fun storedPath(member: QueryMember): String {
            for (name in member.storedNames) {
                val plain = name.isNotEmpty() && (name[0].isLetter() || name[0] == '_') && name.all { it.isLetterOrDigit() || it == '_' }
                if (!plain) throw UnsupportedOperationException("Outside the query spike's slice (docs/spikes/query-dsl/FINDINGS.md): the member " +
                    member.path + " is stored under a name that a JSONPath cannot carry unquoted")
            }
            return member.jsonPath
        }
    }
}
