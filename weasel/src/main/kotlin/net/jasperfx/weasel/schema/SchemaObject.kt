package net.jasperfx.weasel.schema

import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.SqlText

/**
 * A database object the store creates: Weasel's `ISchemaObject`, its DDL half. Every name in the DDL goes through
 * [net.jasperfx.weasel.Identifier] (issue #1). Introspection and deltas are issue #6.
 */
interface SchemaObject {
    val identifier: DbObjectName

    fun writeCreateStatement(migrator: Migrator, writer: SqlText)

    fun writeDropStatement(migrator: Migrator, writer: SqlText)

    /**
     * Append the catalog queries that read this object back (issue #6), each one its own statement
     * ([CommandBuilder.startNewCommand]), values as parameters. [SchemaMigration.determine] runs every object's
     * queries in one round trip and hands the result sets back to [createDelta] in the same order.
     */
    fun configureQueryCommand(builder: CommandBuilder): Unit =
        throw UnsupportedOperationException("${this::class.simpleName} cannot be read back from the database yet")

    /** Read this object's result sets, exactly as many as [configureQueryCommand] appended, and compare. */
    fun createDelta(results: IntrospectionResults): SchemaObjectDelta =
        throw UnsupportedOperationException("${this::class.simpleName} cannot be compared with the database yet")

    /** Every name this object owns (the object itself, its indexes and constraints), for collision checks. */
    fun allNames(): List<DbObjectName> = listOf(identifier)
}

/** The create DDL as text. */
@JvmOverloads
fun SchemaObject.toCreateSql(migrator: Migrator = PostgresqlMigrator()): String =
    SqlText().also { writeCreateStatement(migrator, it) }.toString()

/** The drop DDL as text. */
@JvmOverloads
fun SchemaObject.toDropSql(migrator: Migrator = PostgresqlMigrator()): String =
    SqlText().also { writeDropStatement(migrator, it) }.toString()

/** This object's delta against the database: Weasel's `FindDeltaAsync`. One round trip. */
fun SchemaObject.findDelta(conn: java.sql.Connection): SchemaObjectDelta = SchemaMigration.determine(conn, this).deltas.single()
