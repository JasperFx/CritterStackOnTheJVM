package net.jasperfx.weasel.functions

import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.readBack
import net.jasperfx.weasel.schema.IntrospectionResults
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.schema.SchemaUtils
import net.jasperfx.weasel.schema.SqlTemplate

/**
 * A function: Weasel's `Function` (with `FunctionBase`), its DDL. The body is the function's whole SQL source,
 * written in code (`CREATE OR REPLACE FUNCTION …`), and is written as it is. The drop statements are the ones given,
 * or `drop function if exists <signature>;` parsed from the body. [fetchExisting] reads the function back with
 * `pg_get_functiondef` and its drop statements from the catalog; [FunctionDelta] compares the two bodies.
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

    /**
     * Two statements, as Weasel's: the definition (`pg_get_functiondef`) and one drop statement per overload, built
     * by the server with `format` (`%I`, so a name that needs quoting comes back quoted; Weasel's `%s` did not).
     * The schema and name are parameters.
     */
    override fun configureQueryCommand(builder: CommandBuilder) {
        builder.append("SELECT pg_get_functiondef(pg_proc.oid) FROM pg_proc JOIN pg_namespace as ns ON pg_proc.pronamespace = ns.oid WHERE ns.nspname = ")
            .appendParameter(identifier.schema.value).append(" and proname = ").appendParameter(identifier.name.value)
        builder.startNewCommand()
        builder.append("SELECT format('DROP FUNCTION IF EXISTS %I.%I(%s);', n.nspname, p.proname, pg_get_function_identity_arguments(p.oid)) ")
            .append("FROM pg_proc p LEFT JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace WHERE p.proname = ")
            .appendParameter(identifier.name.value).append(" AND n.nspname = ").appendParameter(identifier.schema.value)
    }

    override fun createDelta(results: IntrospectionResults): FunctionDelta = FunctionDelta(this, readExisting(results))

    /** Both result sets of [configureQueryCommand], always: the function as the database holds it, or null. */
    internal fun readExisting(results: IntrospectionResults): Function? {
        val definition = results.next().use { rs -> if (rs.next()) rs.getString(1) else null }
        val drops = results.next().use { rs ->
            val list = ArrayList<String>()
            while (rs.next()) list += rs.getString(1)
            list
        }
        if (definition.isNullOrEmpty()) return null
        return Function(identifier, definition.trimEnd() + ";", drops)
    }

    /** The function as the database holds it, or null: Weasel's `FetchExistingAsync`. */
    fun fetchExisting(conn: java.sql.Connection): Function? = readBack(conn, this) { readExisting(it) }

    /** This function's delta against the database: Weasel's `FindDeltaAsync`. */
    fun findDelta(conn: java.sql.Connection): FunctionDelta = FunctionDelta(this, fetchExisting(conn))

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
