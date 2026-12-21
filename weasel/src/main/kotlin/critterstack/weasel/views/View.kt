package critterstack.weasel.views

import critterstack.weasel.CommandBuilder
import critterstack.weasel.DbObjectName
import critterstack.weasel.schema.DropAndCreateDelta
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.readBack
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaObjectDelta
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SchemaUtils
import critterstack.weasel.schema.SqlFormatting
import java.sql.Connection

/**
 * A view: Weasel's `View` (with `ViewBase`). [viewSql] is the `SELECT` the developer wrote in code, written as it is.
 * The create statement drops the view first (guarded), as Weasel's does, because `CREATE OR REPLACE VIEW` cannot
 * change a view's columns.
 *
 * The delta compares `pg_get_viewdef` with [viewSql] through Weasel.Core's [ViewSqlNormalizer] (whitespace and case
 * outside literals ignored, a trailing `;` dropped). Weasel's PostgreSQL view compares the raw texts
 * case-insensitively, so any view not written in PostgreSQL's own line layout reported UPDATE on every check.
 * PostgreSQL still re-renders some SQL (qualified columns, added casts), and such a view still reports UPDATE. A
 * missing view is CREATE here (Weasel reports UPDATE, which `AutoCreate.CREATE_ONLY` then refuses).
 */
open class View(name: DbObjectName, val viewSql: String) : SchemaObject {
    /** `schema.name`, or `name` in `public`. */
    constructor(viewName: String, viewSql: String) : this(SchemaUtils.parseObjectName(viewName), viewSql)

    final override var identifier: DbObjectName = SchemaUtils.normalize(name)
        private set

    /** `VIEW` or `MATERIALIZED VIEW`: Weasel's `ViewType`. */
    protected open fun appendViewType(writer: SqlText) {
        writer.append("VIEW")
    }

    /** Weasel's `MoveToSchema`. */
    fun moveToSchema(schemaName: String) {
        identifier = DbObjectName(Identifier.of(SchemaUtils.unquote(schemaName)), identifier.name)
    }

    /** The create DDL with Weasel's concise formatting: Weasel's `ToBasicCreateViewSql`. */
    fun toBasicCreateViewSql(): String =
        SqlText().also { writeCreateStatement(PostgresqlMigrator(SqlFormatting.CONCISE), it) }.toString()

    /** Anything written between the name and `AS` (a materialized view's `USING`). */
    protected open fun writeCreationOptions(writer: SqlText) {}

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        writeDropStatement(migrator, writer)
        writer.append("CREATE ")
        appendViewType(writer)
        writer.append(" ").appendIdentifier(identifier)
        writeCreationOptions(writer)
        writer.append(" AS ").appendFragment(viewSql).append(";").appendLine()
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        writer.append("DROP ")
        appendViewType(writer)
        writer.append(" IF EXISTS ").appendIdentifier(identifier).append(";").appendLine()
    }

    /** The relkind Weasel matches on: `v` for a view, `m` for a materialized view. */
    protected open fun appendViewKind(builder: CommandBuilder) {
        builder.append("'v'")
    }

    override fun configureQueryCommand(builder: CommandBuilder) {
        builder.append("SELECT (CASE WHEN pg_has_role(c.relowner, 'USAGE'::text) THEN LTRIM(pg_get_viewdef(c.oid),' ') ELSE NULL::text END)::information_schema.character_data AS view_definition ")
        builder.append("FROM pg_catalog.pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace ")
        builder.append("WHERE c.relkind = ")
        appendViewKind(builder)
        builder.append(" AND n.nspname = ").appendParameter(identifier.schema.value)
        builder.append(" AND c.relname = ").appendParameter(identifier.name.value)
    }

    override fun createDelta(results: IntrospectionResults): SchemaObjectDelta {
        val existing = results.next().use { rs -> if (rs.next()) Existing(rs.getString(1)) else null }
            ?: return DropAndCreateDelta(this, SchemaPatchDifference.CREATE)
        val same = existing.definition != null && ViewSqlNormalizer.normalize(existing.definition) == ViewSqlNormalizer.normalize(viewSql)
        return DropAndCreateDelta(this, if (same) SchemaPatchDifference.NONE else SchemaPatchDifference.UPDATE)
    }

    /** Whether the view exists: Weasel's `ExistsInDatabaseAsync`. */
    fun existsInDatabase(conn: Connection): Boolean = readBack(conn, this) { r -> r.next().use { it.next() } }

    override fun toString(): String = "View: " + identifier.sql

    private class Existing(val definition: String?)
}

/** A materialized view: Weasel's `MaterializedView`. [accessMethod] is written as a name (`USING heap`). */
open class MaterializedView(name: DbObjectName, viewSql: String) : View(name, viewSql) {
    constructor(viewName: String, viewSql: String) : this(SchemaUtils.parseObjectName(viewName), viewSql)

    override fun appendViewType(writer: SqlText) {
        writer.append("MATERIALIZED VIEW")
    }

    /** The table access method, `USING …`, if any. */
    var accessMethod: String? = null

    fun useAccessMethod(accessMethod: String): MaterializedView = apply { this.accessMethod = accessMethod }

    override fun writeCreationOptions(writer: SqlText) {
        val method = accessMethod
        if (!method.isNullOrEmpty()) writer.append(" USING ").appendIdentifier(Identifier.of(method))
    }

    override fun appendViewKind(builder: CommandBuilder) {
        builder.append("'m'")
    }

    override fun toString(): String = "MaterializedView: " + identifier.sql
}
