package critterstack.weasel.functions

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.SchemaObject

/**
 * A function: Weasel's `Function`, its DDL. [body] is the function's SQL source, written in code (`CREATE OR
 * REPLACE FUNCTION …`); the drop statements are derived from its signature unless given.
 */
open class Function @JvmOverloads constructor(
    override val identifier: DbObjectName,
    val body: String,
    dropStatements: List<String>? = null,
) : SchemaObject {
    private val explicitDrops = dropStatements

    /** The drops: the given ones, else `drop function if exists <signature>;`. */
    fun dropStatements(): List<String> =
        explicitDrops ?: listOf(SqlText().append("drop function if exists ").appendFragment(parseSignature(body)).append(";").toString())

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        writer.appendFragment(body).appendLine()
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        for (drop in dropStatements()) {
            val sql = if (drop.trimEnd().endsWith("cascade", ignoreCase = true) || drop.trimEnd().endsWith("cascade;", ignoreCase = true)) drop
            else drop.trimEnd().trimEnd(';') + " cascade;"
            writer.appendFragment(sql).appendLine()
        }
    }

    companion object {
        /**
         * Weasel's `ParseSignature`: `schema.name(type, type)` from a function body, the argument names dropped.
         */
        @JvmStatic
        fun parseSignature(body: String): String {
            val functionIndex = body.indexOf("FUNCTION", ignoreCase = true)
            val openParen = body.indexOf('(')
            val closeParen = body.indexOf(')')
            val name = body.substring(functionIndex + "function".length, openParen).trim()
            val args = body.substring(openParen + 1, closeParen).trim()
            val types = if (args.isEmpty()) emptyList() else args.split(',').map { a -> a.trim().let { it.substring(it.indexOf(' ') + 1) } }
            return name + "(" + types.joinToString(", ") + ")"
        }

        /** Weasel's `ParseIdentifier`: the function's name from its body. */
        @JvmStatic
        fun parseIdentifier(functionSql: String): DbObjectName {
            val signature = parseSignature(functionSql)
            return DbObjectName.parse(signature.substring(0, signature.indexOf('(')))
        }

        /** Weasel's `ForSql`. */
        @JvmStatic
        fun forSql(sql: String): Function = Function(parseIdentifier(sql), sql)
    }
}
