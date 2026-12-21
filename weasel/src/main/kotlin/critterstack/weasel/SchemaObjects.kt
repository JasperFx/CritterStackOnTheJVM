@file:JvmName("SchemaObjects")

package critterstack.weasel

import critterstack.weasel.functions.Function
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaObjectDeltaWithReason
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.toCreateSql
import critterstack.weasel.schema.toDropSql
import java.sql.Connection

/*
 * Weasel's `SchemaObjectsExtensions` (Weasel.Postgresql): applying, creating and dropping one object, rolling a
 * migration back, and the catalog helpers (schemas, tables, functions). Java calls them as `SchemaObjects.applyChanges
 * (obj, conn)` and so on. Names go in as parameters or through Identifier (issue #1).
 */

/** Read this object back and apply what differs, as `AutoCreate.CREATE_OR_UPDATE` allows: Weasel's `ApplyChangesAsync`. */
fun SchemaObject.applyChanges(conn: Connection) {
    val migration = SchemaMigration.determine(conn, this)
    PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE)
}

/**
 * Apply what differs, as [autoCreate] allows, and say whether anything was applied: Weasel's `MigrateAsync`.
 * Refuses (SchemaMigrationException) a difference [autoCreate] does not allow.
 */
@JvmOverloads
fun SchemaObject.migrate(conn: Connection, autoCreate: AutoCreate = AutoCreate.CREATE_OR_UPDATE): Boolean {
    val migration = SchemaMigration.determine(conn, this)
    if (migration.difference == SchemaPatchDifference.NONE) return false
    migration.assertPatchingIsValid(autoCreate)
    PostgresqlMigrator().applyAll(conn, migration, autoCreate)
    return true
}

/** Execute this object's create DDL: Weasel's `CreateAsync`. */
fun SchemaObject.create(conn: Connection) {
    execute(conn, toCreateSql())
}

/** Execute this object's drop DDL: Weasel's `DropAsync`. */
fun SchemaObject.drop(conn: Connection) {
    execute(conn, toDropSql())
}

/** Undo every delta of this migration on [conn], last first: Weasel's `RollbackAllAsync`. */
fun SchemaMigration.rollbackAll(conn: Connection, migrator: Migrator) {
    val writer = SqlText()
    writeAllRollbacks(writer, migrator)
    val sql = writer.toString()
    if (sql.isNotBlank()) execute(conn, sql)
}

/** `create schema if not exists …`: Weasel's `EnsureSchemaExists`. */
fun Connection.ensureSchemaExists(schemaName: String) {
    execute(this, SqlText().append("create schema if not exists ").appendIdentifier(Identifier.of(schemaName)).append(";").toString())
}

/** `create schema …`: Weasel's `CreateSchemaAsync`. */
fun Connection.createSchema(schemaName: String) {
    execute(this, SqlText().append("create schema if not exists ").appendIdentifier(Identifier.of(schemaName)).append(";").toString())
}

/** `drop schema if exists … cascade`: Weasel's `DropSchemaAsync`. */
fun Connection.dropSchema(schemaName: String) {
    execute(this, SqlText().append("drop schema if exists ").appendIdentifier(Identifier.of(schemaName)).append(" CASCADE;").toString())
}

/** Drop the schema with everything in it, and create it empty: Weasel's `ResetSchemaAsync`. */
fun Connection.resetSchema(schemaName: String) {
    dropSchema(schemaName)
    createSchema(schemaName)
}

/** Every schema in the database, by name: Weasel's `ActiveSchemaNamesAsync`. */
fun Connection.activeSchemaNames(): List<String> =
    createStatement().use { st ->
        st.executeQuery("select nspname from pg_catalog.pg_namespace order by nspname").use { rs ->
            val names = ArrayList<String>()
            while (rs.next()) names += rs.getString(1)
            names
        }
    }

/**
 * The user tables, optionally those whose name is `LIKE` [namePattern] and those in [schemas]: Weasel's
 * `ExistingTablesAsync` (it reads `pg_stat_user_tables`).
 */
@JvmOverloads
fun Connection.existingTables(namePattern: String? = null, schemas: List<String>? = null): List<DbObjectName> {
    val builder = CommandBuilder()
    builder.append("SELECT schemaname, relname FROM pg_stat_user_tables")
    if (!namePattern.isNullOrEmpty()) {
        builder.append(" WHERE relname like ").appendParameter(namePattern)
        if (schemas != null) builder.append(" and schemaname = ANY(").appendParameter(schemas.toTypedArray<String?>()).append(")")
    } else if (schemas != null) {
        builder.append(" WHERE schemaname = ANY(").appendParameter(schemas.toTypedArray<String?>()).append(")")
    }
    return fetchNames(this, builder)
}

/**
 * The functions that are not trigger functions, optionally those whose name is `LIKE` [namePattern] and those in
 * [schemas]: Weasel's `ExistingFunctionsAsync`.
 */
@JvmOverloads
fun Connection.existingFunctions(namePattern: String? = null, schemas: List<String>? = null): List<DbObjectName> {
    val builder = CommandBuilder()
    builder.append("SELECT specific_schema, routine_name FROM information_schema.routines WHERE type_udt_name != 'trigger'")
    if (!namePattern.isNullOrEmpty()) builder.append(" and routine_name like ").appendParameter(namePattern)
    if (schemas != null) builder.append(" and specific_schema = ANY(").appendParameter(schemas.toTypedArray<String?>()).append(")")
    return fetchNames(this, builder)
}

/** Whether a function (not a trigger function) by this name exists: Weasel's `FunctionExistsAsync`. */
fun Connection.functionExists(functionIdentifier: DbObjectName): Boolean {
    val builder = CommandBuilder()
    builder.append("SELECT specific_schema, routine_name FROM information_schema.routines WHERE type_udt_name != 'trigger' and routine_name = ")
        .appendParameter(functionIdentifier.name.value)
        .append(" and specific_schema = ").appendParameter(functionIdentifier.schema.value)
    return fetchNames(this, builder).isNotEmpty()
}

/** The function as the database holds it, or null: Weasel's `FindExistingFunction`. */
fun Connection.findExistingFunction(functionName: DbObjectName): Function? = Function(functionName, null).fetchExisting(this)

/**
 * Run [schemaObject]'s introspection query on its own and hand its result sets to [read]: what Weasel's
 * `FetchExistingAsync` / `ExistsInDatabaseAsync` do for one object.
 */
fun <T> readBack(conn: Connection, schemaObject: SchemaObject, read: (IntrospectionResults) -> T): T {
    val builder = CommandBuilder()
    schemaObject.configureQueryCommand(builder)
    return conn.prepareStatement(builder.compose(null)).use { ps ->
        builder.bind(ps)
        read(IntrospectionResults(ps))
    }
}

/**
 * The delta of an object that is replaced whole when it changes (a view, a trigger, a stored procedure, a
 * user-defined type): Weasel's non-generic `SchemaObjectDelta`. The update drops it, guarded, and creates it again;
 * the rollback of a creation drops it. Weasel writes no rollback at all; the drop is what
 * [critterstack.weasel.schema.SimpleSchemaObjectDelta] writes too.
 */
open class DropAndCreateDelta @JvmOverloads constructor(
    final override val schemaObject: SchemaObject,
    final override val difference: SchemaPatchDifference,
    final override val invalidReason: String? = null,
) : SchemaObjectDeltaWithReason {
    override fun writeUpdate(migrator: Migrator, writer: SqlText) {
        if (difference == SchemaPatchDifference.NONE) return
        schemaObject.writeDropStatement(migrator, writer)
        schemaObject.writeCreateStatement(migrator, writer)
    }

    override fun writeRollback(migrator: Migrator, writer: SqlText) {
        if (difference == SchemaPatchDifference.CREATE) schemaObject.writeDropStatement(migrator, writer)
    }

    override fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText) {}

    override fun toString(): String = "${schemaObject.identifier.qualifiedName}: $difference"
}

private fun fetchNames(conn: Connection, builder: CommandBuilder): List<DbObjectName> =
    conn.prepareStatement(builder.compose(null)).use { ps ->
        builder.bind(ps)
        ps.executeQuery().use { rs ->
            val names = ArrayList<DbObjectName>()
            while (rs.next()) names += DbObjectName(rs.getString(1), rs.getString(2))
            names
        }
    }

private fun execute(conn: Connection, sql: String) {
    conn.createStatement().use { it.execute(sql) } // sql-gate: DDL written by the schema model (SqlText)
}
