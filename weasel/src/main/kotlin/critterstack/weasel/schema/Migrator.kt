package critterstack.weasel.schema

import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import java.sql.Connection

/** How DDL is laid out: Weasel's `SqlFormatting`. */
enum class SqlFormatting { PRETTY, CONCISE }

/** Whether `CREATE TABLE` drops first or guards with `IF NOT EXISTS`: Weasel's `CreationStyle`. */
enum class CreationStyle { DROP_THEN_CREATE, CREATE_IF_NOT_EXISTS }

/** `SECURITY INVOKER` or `SECURITY DEFINER` for generated functions: Weasel's `SecurityRights`. */
enum class SecurityRights { INVOKER, DEFINER }

/** A foreign key's `ON DELETE` / `ON UPDATE` action: Weasel's `CascadeAction`. */
enum class CascadeAction { NO_ACTION, RESTRICT, CASCADE, SET_NULL, SET_DEFAULT }

/**
 * The rules DDL is written under, and how a [SchemaMigration] is applied: Weasel's `Migrator`.
 */
open class Migrator(
    @JvmField var formatting: SqlFormatting = SqlFormatting.PRETTY,
    @JvmField var tableCreation: CreationStyle = CreationStyle.CREATE_IF_NOT_EXISTS,
    @JvmField var upsertRights: SecurityRights = SecurityRights.INVOKER,
    @JvmField var role: String? = null,
    @JvmField var isTransactional: Boolean = true,
) {
    /** Refuse a migration that would drop and recreate an object: Weasel's `RefuseDestructiveChanges`. */
    @JvmField var refuseDestructiveChanges: Boolean = false

    /** Write one delta's update, if it differs: Weasel's `WriteUpdate`. Returns whether anything was written. */
    fun writeUpdate(writer: SqlText, delta: SchemaObjectDelta): Boolean {
        if (delta.difference == SchemaPatchDifference.NONE) return false
        delta.writeUpdate(this, writer)
        return true
    }

    /** `create schema if not exists …` for each schema: Weasel's `WriteSchemaCreationSql`. */
    open fun writeSchemaCreationSql(schemaNames: Iterable<String>, writer: SqlText) {
        for (schema in schemaNames) {
            writer.append("create schema if not exists ").appendIdentifier(Identifier.of(schema)).append(";").appendLine()
        }
    }

    /** `drop schema if exists … cascade` for each schema: Weasel's `WriteSchemaDropSql`. */
    open fun writeSchemaDropSql(schemaNames: Iterable<String>, writer: SqlText) {
        for (schema in schemaNames) {
            writer.append("drop schema if exists ").appendIdentifier(Identifier.of(schema)).append(" cascade;").appendLine()
        }
    }

    /**
     * Apply [migration] on [conn] as [autoCreate] allows: Weasel's `ApplyAllAsync`. Nothing happens for
     * [AutoCreate.NONE] or a migration with no difference. The schemas the changed objects live in are created
     * first; each delta's update then runs as its own statement, all in one transaction when [isTransactional].
     */
    @JvmOverloads
    open fun applyAll(conn: Connection, migration: SchemaMigration, autoCreate: AutoCreate, logger: MigrationLogger = MigrationLogger.DEFAULT) {
        if (autoCreate == AutoCreate.NONE || migration.difference == SchemaPatchDifference.NONE || migration.deltas.isEmpty()) return
        migration.assertPatchingIsValid(autoCreate)

        val statements = ArrayList<String>()
        SqlText().also { writeSchemaCreationSql(migration.changedSchemas, it) }.toString().takeIf { it.isNotBlank() }?.let { statements += it }
        for (delta in migration.deltas) {
            val sql = SqlText()
            if (writeUpdate(sql, delta)) statements += sql.toString()
        }
        execute(conn, statements, logger)
    }

    /** Run [statements] in order, in a transaction when [isTransactional]; on failure roll back and rethrow. */
    protected open fun execute(conn: Connection, statements: List<String>, logger: MigrationLogger) {
        val wasAutoCommit = conn.autoCommit
        if (isTransactional) conn.autoCommit = false
        try {
            for (sql in statements) {
                logger.sqlExecuted(sql)
                try {
                    conn.createStatement().use { it.execute(sql) } // sql-gate: DDL written by the schema model (SqlText)
                } catch (e: java.sql.SQLException) {
                    logger.onFailure(sql, e)
                }
            }
            if (isTransactional) conn.commit()
        } catch (e: Throwable) {
            if (isTransactional) runCatching { conn.rollback() }
            throw e
        } finally {
            if (isTransactional) conn.autoCommit = wasAutoCommit
        }
    }

    companion object {
        /** Template token for the object's schema: Weasel's `Migrator.SCHEMA`. */
        const val SCHEMA: String = "%SCHEMA%"

        /** Template token for the function's name: Weasel's `Migrator.FUNCTION`. */
        const val FUNCTION: String = "%FUNCTION%"

        /** Template token for the function's signature, `schema.name(types)`: Weasel's `Migrator.SIGNATURE`. */
        const val SIGNATURE: String = "%SIGNATURE%"
    }
}

/** Weasel's `PostgresqlMigrator`, for DDL. */
class PostgresqlMigrator @JvmOverloads constructor(
    formatting: SqlFormatting = SqlFormatting.PRETTY,
    tableCreation: CreationStyle = CreationStyle.CREATE_IF_NOT_EXISTS,
) : Migrator(formatting, tableCreation)
