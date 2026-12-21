package critterstack.weasel.schema

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration

/** How DDL is laid out: Weasel's `SqlFormatting`. */
enum class SqlFormatting { PRETTY, CONCISE }

/** Whether `CREATE TABLE` drops first or guards with `IF NOT EXISTS`: Weasel's `CreationStyle`. */
enum class CreationStyle { DROP_THEN_CREATE, CREATE_IF_NOT_EXISTS }

/** `SECURITY INVOKER` or `SECURITY DEFINER` for generated functions: Weasel's `SecurityRights`. */
enum class SecurityRights { INVOKER, DEFINER }

/** A foreign key's `ON DELETE` / `ON UPDATE` action: Weasel's `CascadeAction`. */
enum class CascadeAction { NO_ACTION, RESTRICT, CASCADE, SET_NULL, SET_DEFAULT }

/** The inner step of a script: Weasel's `Action<Migrator, TextWriter>`. A plain interface, so Java can pass a lambda. */
fun interface ScriptStep {
    fun write(migrator: Migrator, writer: SqlText)
}

/**
 * The rules DDL is written under, and how a [SchemaMigration] is applied: Weasel's `Migrator`. The PostgreSQL rules
 * (the guarded schema creation, the transactional script, retries, privileges) are [PostgresqlMigrator]'s; this base
 * keeps Weasel's provider-neutral defaults.
 */
open class Migrator(
    @JvmField var formatting: SqlFormatting = SqlFormatting.PRETTY,
    @JvmField var tableCreation: CreationStyle = CreationStyle.CREATE_IF_NOT_EXISTS,
    @JvmField var upsertRights: SecurityRights = SecurityRights.INVOKER,
    @JvmField var role: String? = null,
    @JvmField var isTransactional: Boolean = true,
) {
    /**
     * Refuse a change that can only be applied by dropping and recreating the object, even under [AutoCreate.ALL]
     * (weasel#600): Weasel's `RefuseDestructiveChanges`. Off by default.
     */
    @JvmField var refuseDestructiveChanges: Boolean = false

    /**
     * The schema the migrator's own bookkeeping lives in (the fingerprint table): Weasel's `DefaultSchemaName`.
     * `public` on PostgreSQL. Settable here, where Weasel fixes it in the constructor, so a deployment (or a test)
     * can keep the stamp out of `public`.
     */
    @JvmField var defaultSchemaName: String = "public"

    /**
     * The command timeout for provisioning statements: `CREATE DATABASE`, `DROP DATABASE` and extension installs
     * (weasel#875): Weasel's `ProvisioningCommandTimeout`, two minutes by default. Zero or negative means no limit.
     * A statement that already has a longer timeout, or none, keeps it.
     */
    @JvmField var provisioningCommandTimeout: Duration = DEFAULT_PROVISIONING_COMMAND_TIMEOUT

    /**
     * Opt-in: stamp a fingerprint of the configured schema's expected DDL after every successful FULL apply, and skip
     * the apply (one SELECT) while the stamp matches: Weasel's `UseSchemaFingerprinting`. A matching stamp is TRUSTED;
     * drift made outside the migrator is not detected while it matches.
     */
    @JvmField var useSchemaFingerprinting: Boolean = false

    /** Extra DDL by name, read from `*.table` / `*.function` files: Weasel's `Templates`. */
    val templates: MutableMap<String, SqlTemplate> = LinkedHashMap()

    /** The template of that name, created empty when it is not there yet (Weasel's `LightweightCache`). */
    fun template(name: String): SqlTemplate = templates.getOrPut(name) { SqlTemplate(name) }

    /** A fingerprint table's name, `{defaultSchemaName}.{tableName}`: Weasel's `FingerprintTableName`. */
    open fun fingerprintTableName(tableName: String): DbObjectName = DbObjectName(defaultSchemaName, tableName)

    /**
     * Read `[name].table` and `[name].function` files from [directory] as templates for extra DDL (grants, mostly):
     * Weasel's `ReadTemplatesAsync`. Shallow; the name is the file name without its extension, lower-cased.
     */
    fun readTemplates(directory: Path) {
        if (!Files.isDirectory(directory)) return
        Files.list(directory).use { files ->
            for (file in files.sorted().toList()) {
                val fileName = file.fileName.toString()
                val dot = fileName.lastIndexOf('.')
                if (dot <= 0) continue
                val name = fileName.substring(0, dot).lowercase()
                when (fileName.substring(dot + 1)) {
                    "function" -> template(name).functionCreation = Files.readString(file)
                    "table" -> template(name).tableCreation = Files.readString(file)
                }
            }
        }
    }

    /**
     * Write [writeStep] through [writeScript] to [filename], creating its directory if it does not exist (a relative
     * one included): Weasel's `WriteTemplatedFile`.
     */
    fun writeTemplatedFile(filename: Path, writeStep: ScriptStep) {
        filename.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        val writer = SqlText()
        writeScript(writer, writeStep)
        Files.writeString(filename, writer.toString())
    }

    /** Write a script with all the rules: Weasel's `WriteScript`. The base writes the step as it is. */
    open fun writeScript(writer: SqlText, writeStep: ScriptStep) {
        writeStep.write(this, writer)
    }

    private fun writeCreation(delta: SchemaObjectDelta, writer: SqlText) {
        if (delta is SchemaObjectDeltaWithDeferrableForeignKeys && delta.hasDeferredForeignKeys) delta.writeCreateWithoutDeferredForeignKeys(this, writer)
        else delta.schemaObject.writeCreateStatement(this, writer)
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

    /** A line executing a script file, for `all.sql`: Weasel's `ToExecuteScriptLine`. */
    open fun toExecuteScriptLine(scriptName: String): String = scriptName

    /**
     * Write one delta's update, if it differs: Weasel's `WriteUpdate`. Returns whether anything was written.
     *
     * CREATE writes the object's creation, holding back deferred foreign keys
     * ([SchemaObjectDeltaWithDeferrableForeignKeys]); UPDATE writes the delta's update. INVALID rebuilds in place when
     * the delta can ([SchemaObjectDeltaWithRebuild]); otherwise it drops and recreates the object, the migrator's one
     * data-destroying branch, which [refuseDestructiveChanges] turns into a [SchemaMigrationException] (weasel#600).
     */
    fun writeUpdate(writer: SqlText, delta: SchemaObjectDelta): Boolean {
        when (delta.difference) {
            SchemaPatchDifference.NONE -> return false
            SchemaPatchDifference.CREATE -> writeCreation(delta, writer)
            SchemaPatchDifference.UPDATE -> delta.writeUpdate(this, writer)
            SchemaPatchDifference.INVALID -> {
                if (delta is SchemaObjectDeltaWithRebuild && delta.canRebuildInPlace) {
                    delta.writeUpdate(this, writer)
                    return true
                }
                if (refuseDestructiveChanges) {
                    throw SchemaMigrationException(
                        "Refusing to drop and recreate ${delta.schemaObject.identifier.qualifiedName} because ${DestructiveChange.describeReason(delta)}, " +
                            "and Migrator.refuseDestructiveChanges is set. Any rows in it would be lost. Clear the flag to allow it, or make the change by hand.")
                }
                delta.schemaObject.writeDropStatement(this, writer)
                writeCreation(delta, writer)
            }
        }
        return true
    }

    /**
     * Write the patch and its drop file: Weasel's `WriteMigrationFileAsync`. The patch creates the schemas of the
     * objects it changes; the drop file rolls back each object it touched and never drops a schema (weasel#706).
     * A relative [filename] is relative to the working directory (Weasel: the application's base directory).
     */
    fun writeMigrationFile(filename: Path, patch: SchemaMigration) {
        writeTemplatedFile(filename) { m, w ->
            if (patch.changedSchemas.isNotEmpty()) m.writeSchemaCreationSql(patch.changedSchemas, w)
            patch.writeAllUpdates(w, m, AutoCreate.ALL)
        }
        writeTemplatedFile(Path.of(SchemaMigration.toDropFileName(filename.toString()))) { m, w -> patch.writeAllRollbacks(w, m) }
    }

    /**
     * Apply [migration] on [conn] as [autoCreate] allows: Weasel's `ApplyAllAsync`. Nothing happens for
     * [AutoCreate.NONE] or a migration with no difference. A drop-and-recreate is announced to [logger] first, once
     * per object, unless [refuseDestructiveChanges] refuses it instead.
     */
    @JvmOverloads
    open fun applyAll(conn: Connection, migration: SchemaMigration, autoCreate: AutoCreate, logger: MigrationLogger = MigrationLogger.DEFAULT) {
        if (autoCreate == AutoCreate.NONE || migration.difference == SchemaPatchDifference.NONE || migration.deltas.isEmpty()) return
        migration.assertPatchingIsValid(autoCreate)

        // Before any statement runs: the drop-and-recreate warning (weasel#600), and the drops an add-only table
        // withheld (weasel#629). Only a migration that runs says either.
        if (!refuseDestructiveChanges) {
            for (delta in migration.deltas) if (DestructiveChange.dropsAndRecreates(delta)) logger.destructiveChange(DestructiveChange.describe(delta))
        }
        for (delta in migration.deltas) {
            if (delta is SchemaObjectDeltaWithWithheldDrops && delta.withheldDrops.isNotEmpty()) {
                logger.withheldDrop(AddOnlyMigration.describe(delta.schemaObject.identifier, delta.withheldDrops))
            }
        }

        executeDelta(migration, conn, autoCreate, logger)
    }

    /**
     * Run the migration's DDL: Weasel's `executeDelta`. The base writes the schemas and every update as one script
     * and runs it as one command.
     */
    protected open fun executeDelta(migration: SchemaMigration, conn: Connection, autoCreate: AutoCreate, logger: MigrationLogger) {
        val writer = SqlText()
        if (migration.schemas.isNotEmpty()) writeSchemaCreationSql(migration.schemas, writer)
        migration.writeAllUpdates(writer, this, autoCreate)
        val sql = writer.toString()
        if (sql.isBlank()) return
        logger.sqlExecuted(sql)
        try {
            conn.createStatement().use { it.execute(sql) } // sql-gate: DDL written by the schema model (SqlText)
        } catch (e: SQLException) {
            logger.onFailure(sql, translateMigrationFailure(conn, sql, e))
        }
    }

    /**
     * Run the rollback SQL [SchemaMigration.rollbackAll] wrote, one command per batch ([splitIntoBatches]):
     * Weasel's `executeRollback`.
     */
    open fun executeRollback(migration: SchemaMigration, conn: Connection, sql: String) {
        for (batch in splitIntoBatches(sql)) {
            if (batch.isBlank()) continue
            conn.createStatement().use { it.execute(batch) } // sql-gate: rollback DDL written by the schema model (SqlText)
        }
    }

    /**
     * The order [SchemaMigration.writeAllRollbacks] undoes deltas in: Weasel's `OrderRollbacks`. The base keeps the
     * order they were applied in, as Weasel does.
     */
    open fun orderRollbacks(deltas: List<SchemaObjectDelta>): List<SchemaObjectDelta> = deltas

    /** Split rendered DDL into separately sent commands: Weasel's `SplitIntoBatches`. One piece by default. */
    open fun splitIntoBatches(sql: String): List<String> = listOf(sql)

    /**
     * The most parameters one introspection command may bind: Weasel's `MaxParametersPerCommand`. 60,000 leaves
     * headroom under pgJDBC's 65,535.
     */
    open val maxParametersPerCommand: Int get() = 60_000

    /**
     * Was [exception] a refusal for want of privilege, rather than a wrong statement: Weasel's `IsInsufficientPrivilege`
     * (weasel#598). The base says no.
     */
    open fun isInsufficientPrivilege(exception: Throwable): Boolean = false

    /** The login [conn] is using, for [InsufficientDatabasePrivilegeException]: Weasel's `RoleFor`. */
    open fun roleFor(conn: Connection): String? = runCatching { conn.metaData?.userName }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * [exception] wrapped in [InsufficientDatabasePrivilegeException] when [isInsufficientPrivilege] recognises it;
     * otherwise [exception] itself: Weasel's `TranslateMigrationFailure`.
     */
    fun translateMigrationFailure(conn: Connection, statement: String?, exception: Throwable): Throwable {
        if (!isInsufficientPrivilege(exception)) return exception
        val database = runCatching { conn.catalog }.getOrNull()
        return InsufficientDatabasePrivilegeException(roleFor(conn), database, statement, exception)
    }

    /**
     * Is [exception] a transient failure to CONNECT (as opposed to a failure of the migration), so that retrying the
     * work after a backoff is likely to succeed: Weasel's `IsTransientConnectionFailure` (weasel#356). The base says no.
     */
    open fun isTransientConnectionFailure(exception: Throwable): Boolean = false

    /**
     * Did [exception] come from reading the catalog while another applier rewrote it, so that reading again is likely
     * to succeed: Weasel's `IsConcurrentIntrospectionFailure` (weasel#723). The base, and PostgreSQL, say no.
     */
    open fun isConcurrentIntrospectionFailure(exception: Throwable): Boolean = false

    /**
     * An engine-managed column name that must never be written as a real column: Weasel's `IsSystemColumn`
     * (weasel#290). The base reserves nothing.
     */
    open fun isSystemColumn(columnName: String): Boolean = false

    /** The column type for a JSON document when a model names none: Weasel's `DefaultJsonColumnType`. */
    open val defaultJsonColumnType: String get() = "jsonb"

    /**
     * Refuse a name the migration path would create that the database cannot hold: Weasel's `AssertValidIdentifier`.
     * On the JVM every name is quoted like `quote_ident` ([Identifier]), so only what PostgreSQL cannot store
     * faithfully is refused: an empty name, a NUL, more than 63 bytes.
     */
    open fun assertValidIdentifier(name: String) {
        Identifier.of(name)
    }

    /**
     * [assertValidIdentifier] without the length limit, for a column, primary key or check constraint name, which is
     * only ever written inside its own table's DDL (weasel#485): Weasel's `AssertValidLocalIdentifier`.
     */
    open fun assertValidLocalIdentifier(name: String) {
        require(name.isNotEmpty()) { "An identifier cannot be empty" }
        require(name.indexOf('\u0000') < 0) { "An identifier cannot contain a NUL character" }
    }

    /**
     * SQL that deletes every row of [tables] (child first): Weasel's `GenerateDeleteAllSql`. The base deletes table by
     * table.
     */
    @JvmOverloads
    open fun generateDeleteAllSql(tables: List<DbObjectName>, resetIdentity: Boolean = true): String {
        val writer = SqlText()
        for (table in tables) writer.append("DELETE FROM ").appendIdentifier(table).append(";").appendLine()
        return writer.toString()
    }

    /** Release the pooled connections behind [conn]: Weasel's `ReleaseConnectionPoolAsync`. The base does nothing. */
    open fun releaseConnectionPool(conn: Connection?) {}

    companion object {
        /** Template token for the object's schema: Weasel's `Migrator.SCHEMA`. */
        const val SCHEMA: String = "%SCHEMA%"

        /** Template token for the table's name: Weasel's `Migrator.TABLENAME`. */
        const val TABLENAME: String = "%TABLENAME%"

        /** Template token for the function's name: Weasel's `Migrator.FUNCTION`. */
        const val FUNCTION: String = "%FUNCTION%"

        /** Template token for the function's signature, `schema.name(types)`: Weasel's `Migrator.SIGNATURE`. */
        const val SIGNATURE: String = "%SIGNATURE%"

        /** Template token for the column list: Weasel's `Migrator.COLUMNS`. */
        const val COLUMNS: String = "%COLUMNS%"

        /** Template token for the non-id columns: Weasel's `Migrator.NON_ID_COLUMNS`. */
        const val NON_ID_COLUMNS: String = "%NON_ID_COLUMNS%"

        /** Template token for the metadata columns: Weasel's `Migrator.METADATA_COLUMNS`. */
        const val METADATA_COLUMNS: String = "%METADATA_COLUMNS%"

        /** Two minutes: Weasel's `DefaultProvisioningCommandTimeout`. */
        @JvmField
        val DEFAULT_PROVISIONING_COMMAND_TIMEOUT: Duration = Duration.ofMinutes(2)

        /** Why a delta needs a drop and recreate: [DestructiveChange.describeReason]. */
        @JvmStatic
        fun describeDestructiveReason(delta: SchemaObjectDelta): String = DestructiveChange.describeReason(delta)
    }
}
