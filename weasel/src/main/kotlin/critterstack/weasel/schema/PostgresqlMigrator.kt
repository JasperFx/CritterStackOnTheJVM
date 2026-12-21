package critterstack.weasel.schema

import com.zaxxer.hikari.HikariDataSource
import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.tables.IndexDefinition
import critterstack.weasel.tables.Table
import critterstack.weasel.Sequence
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement
import java.time.Duration
import java.util.concurrent.ThreadLocalRandom

/**
 * A schema object whose creation is provisioning (an extension install, weasel#875): its update runs as a command of
 * its own, under [Migrator.provisioningCommandTimeout] instead of the connection's timeout.
 */
interface ProvisioningSchemaObject : SchemaObject

/**
 * A delta whose statements need a transaction block of their own (a `LOCK TABLE`, as a partitioning rebuild takes,
 * weasel#882). When a migration holds one, [PostgresqlMigrator] wraps every command but a concurrent index build in
 * `begin;` / `commit;`, and hands the deltas a writer that says so ([SqlText.runsInOneTransaction]), so the delta
 * writes no transaction of its own. Weasel tests for `TableDelta { PartitionDelta: Rebuild }`; this is that test as an
 * interface, so it needs no dependency on the table package.
 */
interface SchemaObjectDeltaNeedingTransactionBlock : SchemaObjectDelta {
    val needsTransactionBlock: Boolean
}

/** One command of a migration: Weasel's `(Sql, Provisioning, ExplicitTransaction)` tuple. */
data class MigrationCommand(val sql: String, val provisioning: Boolean, val explicitTransaction: Boolean)

/** Weasel's `PostgresqlMigrator`: PostgreSQL's DDL rules and how a migration is applied. */
open class PostgresqlMigrator @JvmOverloads constructor(
    formatting: SqlFormatting = SqlFormatting.PRETTY,
    tableCreation: CreationStyle = CreationStyle.CREATE_IF_NOT_EXISTS,
) : Migrator(formatting, tableCreation) {

    /**
     * PostgreSQL's NAMEDATALEN: Weasel's `NameDataLength`, 64. A name must be shorter; [Identifier] enforces the same
     * limit in bytes (63).
     */
    @JvmField var nameDataLength: Int = 64

    /**
     * Build an index added to a table that already exists with `CREATE INDEX CONCURRENTLY`: Weasel's
     * `BuildIndexesConcurrentlyOnAlter`. Read by the table delta.
     */
    @JvmField var buildIndexesConcurrentlyOnAlter: Boolean = false

    /** Is [connection] a PostgreSQL connection: Weasel's `MatchesConnection`. */
    fun matchesConnection(connection: Connection): Boolean =
        runCatching { connection.isWrapperFor(org.postgresql.PGConnection::class.java) }.getOrDefault(false)

    /** A table: Weasel's `CreateTable`. */
    fun createTable(identifier: DbObjectName): Table = Table(identifier)

    /** A sequence: Weasel's `CreateSequence`. */
    fun createSequence(identifier: DbObjectName): Sequence = Sequence(identifier)

    /**
     * A database to add tables to, on [dataSource]: Weasel's `CreateDatabase(DbDataSource, identifier)`. Named after the
     * URL's database unless [identifier] is given. The data source stays the caller's.
     */
    @JvmOverloads
    fun createDatabase(dataSource: javax.sql.DataSource, identifier: String? = null): critterstack.weasel.migrations.DatabaseWithTables {
        val name = identifier ?: critterstack.weasel.connections.JdbcUrls.of(dataSource)
            ?.let { runCatching { critterstack.weasel.connections.JdbcUrls.parse(it).database }.getOrNull() }
            ?.takeIf { it.isNotEmpty() } ?: "weasel"
        return critterstack.weasel.migrations.DatabaseWithTables(name, dataSource, AutoCreate.ALL, ownsDataSource = false)
    }

    /**
     * Create the database [jdbcUrl] names if it does not exist, connecting to `postgres` on the same server with
     * [properties] (credentials): Weasel's `EnsureDatabaseExistsAsync`. Only the database; no schema. A concurrent
     * creator winning the race is the outcome wanted anyway (weasel#415).
     */
    fun ensureDatabaseExists(jdbcUrl: String, properties: java.util.Properties) {
        val databaseName = critterstack.weasel.connections.JdbcUrls.parse(jdbcUrl).database
        require(databaseName.isNotEmpty()) { "The JDBC URL does not specify a database name." }
        val adminUrl = critterstack.weasel.connections.JdbcUrls.withDatabase(jdbcUrl, "postgres")
        java.sql.DriverManager.getConnection(adminUrl, properties).use { admin ->
            if (critterstack.weasel.migrations.PostgresqlDatabases.databaseExists(admin, databaseName)) return
            try {
                critterstack.weasel.migrations.DatabaseSpecification().buildDatabase(admin, databaseName, provisioningCommandTimeout)
            } catch (e: SQLException) {
                if (e.sqlState != "42P04") throw e
            }
        }
    }

    /**
     * The transactional script (a `DO` block) with the role set around the step: Weasel's `WriteScript`. The role is
     * a name, so it is quoted like `quote_ident` (Weasel wrote it bare). The `DO` block is one transaction already,
     * and plpgsql has no BEGIN / COMMIT statements to open another: the step is written into a writer that says so
     * ([SqlText.runsInOneTransaction], Weasel's `OneTransactionWriter`), so a delta that needs a transaction block (a
     * partitioning rebuild, weasel#882) leaves its own out.
     */
    override fun writeScript(writer: SqlText, writeStep: ScriptStep) {
        if (isTransactional) writer.append("DO LANGUAGE plpgsql \$tran\$").appendLine().append("BEGIN").appendLine().appendLine()
        val role = role
        if (!role.isNullOrEmpty()) writer.append("SET ROLE ").appendIdentifier(Identifier.of(role)).append(";").appendLine().appendLine()
        if (isTransactional) {
            val step = SqlText.inOneTransaction()
            writeStep.write(this, step)
            writer.appendFragment(step.toString())
        } else {
            writeStep.write(this, writer)
        }
        if (!role.isNullOrEmpty()) writer.append("RESET ROLE;").appendLine().appendLine()
        if (isTransactional) writer.appendLine().append("END;").appendLine().append("\$tran\$;").appendLine()
    }

    /**
     * Each schema created behind two guards (Weasel's `WriteSchemaCreationSql`): a `pg_namespace` existence check
     * first, so a role with CREATE on the schema but not on the database is not refused 42501 for a schema that is
     * already there; then the create, with `duplicate_schema` / `unique_violation` swallowed, because two sessions
     * can both pass the check (#282). The check reads the bare name (a delimited name is unquoted first), as a
     * parameter-free escaped literal; the create writes it as an [Identifier]. Unlike Weasel, the create is a static
     * statement rather than an `EXECUTE` of a string, so the name is never inside a string literal.
     */
    override fun writeSchemaCreationSql(schemaNames: Iterable<String>, writer: SqlText) {
        writer.append("DO \$\$").appendLine().append("BEGIN").appendLine()
        for (schemaName in schemaNames) {
            val bare = SchemaUtils.unquote(schemaName)
            writer.append("      IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ").appendEscapedLiteral(bare).append(") THEN").appendLine()
                .append("        BEGIN").appendLine()
                .append("          CREATE SCHEMA IF NOT EXISTS ").appendIdentifier(Identifier.of(bare)).append(";").appendLine()
                .append("        EXCEPTION").appendLine()
                .append("          WHEN duplicate_schema THEN NULL;").appendLine()
                .append("          WHEN unique_violation THEN NULL;").appendLine()
                .append("        END;").appendLine()
                .append("      END IF;").appendLine()
        }
        writer.append("END").appendLine().append("\$\$;").appendLine().appendLine()
    }

    override fun writeSchemaDropSql(schemaNames: Iterable<String>, writer: SqlText) {
        for (schemaName in schemaNames) SchemaObjects.writeDropSchema(writer, schemaName, CascadeAction.CASCADE)
    }

    /** `\i script`, psql's include: Weasel's `ToExecuteScriptLine`. */
    override fun toExecuteScriptLine(scriptName: String): String = "\\i $scriptName"

    /** 42501 insufficient_privilege, anywhere in the chain: Weasel's `IsInsufficientPrivilege`. */
    override fun isInsufficientPrivilege(exception: Throwable): Boolean =
        ExceptionChain.flatten(exception).any { it is SQLException && it.sqlState == INSUFFICIENT_PRIVILEGE }

    /** Any 53300 / 53400 / 57P03 in the chain (wrapped or aggregated, weasel#356): Weasel's `IsTransientConnectionFailure`. */
    override fun isTransientConnectionFailure(exception: Throwable): Boolean =
        ExceptionChain.flatten(exception).any { it is SQLException && isTransientConnectionFailure(it.sqlState) }

    /** PostgreSQL's implicit system columns, case-insensitively (`oid` is a user column since 12): weasel#290. */
    override fun isSystemColumn(columnName: String): Boolean = columnName.lowercase() in SYSTEM_COLUMNS

    /** Name shorter than [nameDataLength], and storable by [Identifier]. */
    override fun assertValidIdentifier(name: String) {
        assertValidLocalIdentifier(name)
        require(name.length < nameDataLength) { "The identifier '${name.replace("'", "''")}' is longer than ${nameDataLength - 1} characters" } // sql-gate: an exception message, not SQL
        Identifier.of(name)
    }

    /** `TRUNCATE TABLE a, b RESTART IDENTITY CASCADE;`: Weasel's `GenerateDeleteAllSql`. Names are quoted. */
    override fun generateDeleteAllSql(tables: List<DbObjectName>, resetIdentity: Boolean): String {
        if (tables.isEmpty()) return ""
        val writer = SqlText().append("TRUNCATE TABLE ")
        tables.forEachIndexed { i, table -> if (i > 0) writer.append(", "); writer.appendIdentifier(table) }
        if (resetIdentity) writer.append(" RESTART IDENTITY")
        return writer.append(" CASCADE;").toString()
    }

    /**
     * Evict the idle connections of the pool behind a Hikari data source. A plain JDBC connection has no pool to
     * clear. [critterstack.weasel.migrations.PostgresqlDatabase] clears its own data source directly.
     */
    override fun releaseConnectionPool(conn: Connection?) {}

    /** Release the idle connections of [dataSource] if it is a pool: Hikari's soft eviction. */
    fun releaseConnectionPool(dataSource: javax.sql.DataSource) {
        val hikari = runCatching { dataSource.unwrap(HikariDataSource::class.java) }.getOrNull() ?: return
        if (!hikari.isClosed) hikari.hikariPoolMXBean?.softEvictConnections()
    }

    override fun executeDelta(migration: SchemaMigration, conn: Connection, autoCreate: AutoCreate, logger: MigrationLogger) =
        executeDelta(migration, conn, autoCreate, logger, 0)

    private fun executeDelta(migration: SchemaMigration, conn: Connection, autoCreate: AutoCreate, logger: MigrationLogger, lostRaces: Int) {
        for (command in buildMigrationCommands(migration, autoCreate)) {
            logger.sqlExecuted(command.sql)
            try {
                executeWithConcurrencyRetry(conn, command)
            } catch (e: Exception) {
                if (command.explicitTransaction) rollbackQuietly(conn)

                val pg = e as? PSQLException
                if (lostRaces < MAX_LOST_CREATE_RACES && pg != null && isLostCreateRace(pg.sqlState, pg.serverErrorMessage?.schema)) {
                    // Another session created what this command was creating and committed it (weasel#918): the
                    // migration is stale rather than wrong, so determine it again and apply what is still missing.
                    val objects = migration.deltas.map { it.schemaObject }
                    val redetermined = SchemaMigration.determine(conn, this, objects)
                    if (redetermined.difference != SchemaPatchDifference.NONE) {
                        executeDelta(redetermined, conn, autoCreate, logger, lostRaces + 1)
                    }
                    return
                }

                logger.onFailure(command.sql, translateMigrationFailure(conn, command.sql, e))
            }
        }
    }

    /**
     * The migration's DDL in execution order, one entry per command: Weasel's `BuildMigrationCommands`. Index creation
     * between the index markers is split out (a concurrent build cannot run in a transaction block); an object that is
     * [ProvisioningSchemaObject] runs as a provisioning command of its own (weasel#875). When a delta needs a
     * transaction block, every other command is wrapped in `begin;` / `commit;` (weasel#882), and the deltas write into
     * a writer that says so ([SqlText.runsInOneTransaction]). The foreign keys held back to the end of the migration
     * ([SchemaMigration.writeDeferredForeignKeys]) are written last.
     */
    internal fun buildMigrationCommands(migration: SchemaMigration, autoCreate: AutoCreate): List<MigrationCommand> {
        migration.assertPatchingIsValid(autoCreate)

        val explicitTransactions = migration.deltas.any { it is SchemaObjectDeltaNeedingTransactionBlock && it.needsTransactionBlock }
        val commands = ArrayList<MigrationCommand>()
        fun newWriter() = if (explicitTransactions) SqlText.inOneTransaction() else SqlText()
        var writer = newWriter()

        fun flush() {
            for ((sql, concurrentIndex) in splitOnIndexCreation(writer.toString())) {
                if (explicitTransactions && !concurrentIndex && sql.isNotBlank()) {
                    commands += MigrationCommand(SqlText().append("begin;").appendLine().appendFragment(sql).appendLine().append("commit;").appendLine().toString(), false, true)
                } else if (sql.isNotBlank()) {
                    commands += MigrationCommand(sql, false, false)
                }
            }
            writer = newWriter()
        }

        if (migration.schemas.isNotEmpty()) writeSchemaCreationSql(migration.schemas, writer)

        for (delta in migration.deltas) {
            if (delta.schemaObject is ProvisioningSchemaObject) {
                val provisioning = SqlText()
                if (writeUpdate(provisioning, delta)) {
                    flush()
                    commands += MigrationCommand(provisioning.toString(), true, false)
                }
                continue
            }
            writeUpdate(writer, delta)
        }

        migration.writeDeferredForeignKeys(writer, this)
        flush()
        return commands
    }

    private fun executeWithConcurrencyRetry(conn: Connection, command: MigrationCommand) {
        var attempt = 1
        while (true) {
            try {
                conn.createStatement().use { statement ->
                    if (command.provisioning) withProvisioningTimeout(statement, provisioningCommandTimeout)
                    statement.execute(command.sql) // sql-gate: DDL written by the schema model (SqlText)
                }
                return
            } catch (e: SQLException) {
                if (attempt >= MAX_CONCURRENCY_RETRIES || !isTransientCatalogConcurrency(e.sqlState, e.message)) throw e
                Thread.sleep(50L * attempt + ThreadLocalRandom.current().nextLong(50))
                // BEGIN left the transaction aborted rather than rolled back, so running the command again would 25P02
                if (command.explicitTransaction) rollbackQuietly(conn)
                attempt++
            }
        }
    }

    private fun rollbackQuietly(conn: Connection) {
        runCatching { if (!conn.isClosed) conn.createStatement().use { it.execute("rollback;") } }
    }

    companion object {
        /**
         * Do the statements a delta writes into [writer] already run in one transaction the migrator opened: Weasel's
         * `RunsInOneTransaction`. True for every command of a migration with a partitioning rebuild in it, and for the
         * `DO` block of a transactional script ([Migrator.isTransactional]).
         */
        @JvmStatic
        fun runsInOneTransaction(writer: SqlText): Boolean = writer.runsInOneTransaction

        private const val INSUFFICIENT_PRIVILEGE = "42501"
        private const val MAX_LOST_CREATE_RACES = 3
        private const val MAX_CONCURRENCY_RETRIES = 3
        private val SYSTEM_COLUMNS = setOf("tableoid", "xmin", "cmin", "xmax", "cmax", "ctid")

        /**
         * 40001 serialization_failure, 40P01 deadlock_detected, and XX000 only when the message is "tuple concurrently
         * updated" (weasel#293): Weasel's `IsTransientCatalogConcurrency`.
         */
        @JvmStatic
        fun isTransientCatalogConcurrency(sqlState: String?, messageText: String?): Boolean = when (sqlState) {
            "40001", "40P01" -> true
            "XX000" -> messageText != null && messageText.contains("tuple concurrently updated", ignoreCase = true)
            else -> false
        }

        /**
         * A create that lost the race with another session creating the same object (weasel#918): 23505 on a
         * `pg_catalog` index, 42P07 duplicate_table, 42710 duplicate_object. Weasel's `IsLostCreateRace`.
         */
        @JvmStatic
        fun isLostCreateRace(sqlState: String?, schemaName: String?): Boolean = when (sqlState) {
            "23505" -> schemaName == "pg_catalog"
            "42P07", "42710" -> true
            else -> false
        }

        /** 53300 too_many_connections, 53400 configuration_limit_exceeded, 57P03 cannot_connect_now (weasel#356). */
        @JvmStatic
        fun isTransientConnectionFailure(sqlState: String?): Boolean = sqlState == "53300" || sqlState == "53400" || sqlState == "57P03"

        /** `create schema if not exists x;`: Weasel's `CreateSchemaStatementFor`. */
        @JvmStatic
        fun createSchemaStatementFor(schemaName: String): String =
            SqlText().append("create schema if not exists ").appendIdentifier(Identifier.of(SchemaUtils.unquote(schemaName))).append(";").toString()

        /**
         * The query timeout, in whole seconds, a provisioning statement gets: only ever longer than the statement's own
         * ([currentSeconds], 0 = none), never shorter; a zero or negative [provisioning] means no limit. Weasel's
         * `WithProvisioningTimeout`, as a pure function.
         */
        @JvmStatic
        fun provisioningTimeoutSeconds(currentSeconds: Int, provisioning: Duration): Int {
            if (currentSeconds == 0) return 0
            val seconds = timeoutSeconds(provisioning)
            return if (seconds == 0) 0 else maxOf(currentSeconds, seconds)
        }

        /** [provisioning] in whole seconds, rounded up; 0 (no limit) for zero or negative. */
        @JvmStatic
        fun timeoutSeconds(provisioning: Duration): Int =
            if (provisioning.isZero || provisioning.isNegative) 0
            else Math.ceilDiv(provisioning.toMillis(), 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        /**
         * Give [statement] the provisioning timeout as its JDBC query timeout. A statement whose own timeout is set
         * keeps it when it is longer ([provisioningTimeoutSeconds]). A JDBC statement's 0 means "not set" rather than
         * a limit some connection setting chose (JDBC has no connection-wide command timeout to defer to), so it
         * takes the provisioning timeout.
         */
        @JvmStatic
        fun withProvisioningTimeout(statement: Statement, provisioning: Duration): Statement {
            val current = statement.queryTimeout
            statement.queryTimeout = if (current == 0) timeoutSeconds(provisioning) else provisioningTimeoutSeconds(current, provisioning)
            return statement
        }

        /**
         * The script split on the index-creation markers, each part flagged with whether it is a concurrent index
         * build: Weasel's `splitOnIndexCreation`.
         */
        internal fun splitOnIndexCreation(script: String): List<Pair<String, Boolean>> {
            val begin = IndexDefinition.INDEX_CREATION_BEGIN_COMMENT
            val end = IndexDefinition.INDEX_CREATION_END_COMMENT
            val parts = ArrayList<Pair<String, Boolean>>()
            var position = 0
            while (position < script.length) {
                val b = script.indexOf(begin, position)
                if (b < 0) { parts += script.substring(position) to false; break }
                if (b > position) parts += script.substring(position, b) to false
                val start = b + begin.length
                val e = script.indexOf(end, start)
                if (e < 0) { if (start < script.length) parts += script.substring(start) to true; break }
                if (e > start) parts += script.substring(start, e) to true
                position = e + end.length
            }
            return parts
        }
    }
}

/** Every exception in a chain: causes, suppressed (an aggregate) and JDBC's next exceptions. Weasel's `ExceptionChain`. */
object ExceptionChain {
    @JvmStatic
    fun flatten(exception: Throwable): List<Throwable> {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        val result = ArrayList<Throwable>()
        val stack = ArrayDeque<Throwable>()
        stack.addLast(exception)
        while (stack.isNotEmpty()) {
            val e = stack.removeFirst()
            if (!seen.add(e)) continue
            result += e
            e.cause?.let { stack.addLast(it) }
            e.suppressed.forEach { stack.addLast(it) }
            if (e is SQLException) e.nextException?.let { stack.addLast(it) }
        }
        return result
    }
}
