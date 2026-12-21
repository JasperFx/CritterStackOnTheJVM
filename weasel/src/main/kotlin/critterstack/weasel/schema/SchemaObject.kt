package critterstack.weasel.schema

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText

/**
 * A database object the store creates: Weasel's `ISchemaObject`, its DDL half. Every name in the DDL goes through
 * [critterstack.weasel.Identifier] (issue #1). Introspection and deltas are issue #6.
 */
interface SchemaObject {
    val identifier: DbObjectName

    fun writeCreateStatement(migrator: Migrator, writer: SqlText)

    fun writeDropStatement(migrator: Migrator, writer: SqlText)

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
