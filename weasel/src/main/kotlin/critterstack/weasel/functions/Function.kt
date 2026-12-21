package critterstack.weasel.functions

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaUtils
import critterstack.weasel.schema.SqlTemplate

/**
 * A function: Weasel's `Function` (with `FunctionBase`), its DDL. The body is the function's whole SQL source,
 * written in code (`CREATE OR REPLACE FUNCTION …`), and is written as it is. The drop statements are the ones given,
 * or `drop function if exists <signature>;` parsed from the body. Reading the existing function and its delta are
 * issue #6.
 */
open class Function @JvmOverloads constructor(
    identifier: DbObjectName,
    private val rawBody: String?,
    dropStatements: List<String>? = null,
) : SchemaObject {
    /** For a subclass that writes its own body (see [UpsertFunction]). */
    protected constructor(identifier: DbObjectName) : this(identifier, null, null)

    /** A name part the caller delimited is unquoted, as Weasel's `PostgresqlObjectName.From` does. */
    final override val identifier: DbObjectName = SchemaUtils.normalize(identifier)

    private val explicitDrops: List<String>? = dropStatements

    /** Marked for removal by [forRemoval]: it creates nothing and has no drops of its own. */
    var isRemoved: Boolean = false
        protected set

    /** The body as the create statement writes it: Weasel's `Body()`. */
    @JvmOverloads
    fun body(migrator: Migrator = PostgresqlMigrator()): String = SqlText().also { writeCreateStatement(migrator, it) }.toString()

    /** The given drops if there are any; none for a removed function; else `drop function if exists <signature>;`. */
    open fun dropStatements(): List<String> {
        val given = explicitDrops
        if (!given.isNullOrEmpty()) return given
        if (isRemoved) return emptyList()
        return listOf(SqlText().append("drop function if exists ").appendFragment(parseSignature(body())).append(";").toString())
    }

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        rawBody?.let { writer.appendFragment(it) }
        writer.appendLine()
    }

    /** Each drop statement on its own line, as Weasel's `FunctionBase.WriteDropStatement` writes them. */
    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        for (drop in dropStatements()) writer.appendFragment(drop).appendLine()
    }

    /**
     * [template] with [Migrator.SCHEMA], [Migrator.FUNCTION] and [Migrator.SIGNATURE] substituted. The names go in
     * quoted like `quote_ident` (Weasel substituted them raw); the signature is the body's own SQL.
     */
    fun buildTemplate(template: String): String = substitute(template, identifier, parseSignature(body()))

    /** The function-creation half of [template], if it has one, after the function. */
    fun writeTemplate(migrator: Migrator, template: SqlTemplate?, writer: SqlText) {
        val text = template?.functionCreation
        if (!text.isNullOrEmpty()) writer.appendFragment(buildTemplate(text)).appendLine()
    }

    override fun toString(): String = "Function: " + identifier.sql

    companion object {
        /**
         * Weasel's `ParseSignature`: `schema.name(type, type)` from a function body, each argument's name dropped (the
         * text up to its first space). Pure text: the name and types are the body's own SQL.
         */
        @JvmStatic
        fun parseSignature(body: String): String {
            val functionIndex = body.indexOf("FUNCTION", ignoreCase = true)
            val openParen = body.indexOf('(')
            val closeParen = body.indexOf(')')
            val name = body.substring(functionIndex + "function".length, openParen).trim()
            val args = body.substring(openParen + 1, closeParen).trim()
            val types = args.split(',').map { a -> a.trim().let { it.substring(it.indexOf(' ') + 1) } }
            return name + "(" + types.joinToString(", ") + ")"
        }

        /** Weasel's `ParseIdentifier`: the function's name from its body, delimiters stripped. */
        @JvmStatic
        fun parseIdentifier(functionSql: String): DbObjectName {
            val signature = parseSignature(functionSql)
            return SchemaUtils.parseObjectName(signature.substring(0, signature.indexOf('(')))
        }

        /** Weasel's `ForSql`: a function whose name is read from its body. */
        @JvmStatic
        fun forSql(sql: String): Function = Function(parseIdentifier(sql), sql)

        /** Weasel's `ForRemoval`: a function to drop, with no body. */
        @JvmStatic
        fun forRemoval(identifier: String): Function = forRemoval(SchemaUtils.parseObjectName(identifier))

        @JvmStatic
        fun forRemoval(identifier: DbObjectName): Function = Function(identifier, null).also { it.isRemoved = true }

        internal fun substitute(template: String, identifier: DbObjectName, signature: String): String =
            template
                .replace(Migrator.SCHEMA, identifier.schema.sql)
                .replace(Migrator.FUNCTION, identifier.name.sql)
                .replace(Migrator.SIGNATURE, signature)
    }
}
