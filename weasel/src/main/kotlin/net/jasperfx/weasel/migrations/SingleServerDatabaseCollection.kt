package net.jasperfx.weasel.migrations

import net.jasperfx.internal.KeyLookup
import net.jasperfx.weasel.connections.DataSourceFactory
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.PostgresqlMigrator
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.Statement
import java.time.Duration
import javax.sql.DataSource

/**
 * Databases created on demand on one server, one per name, and cached: Weasel's `SingleServerDatabaseCollection<T>`.
 * One blocking path: Weasel's asynchronous and synchronous paths (weasel#839) are the same call on the JVM.
 */
abstract class SingleServerDatabaseCollection<T : PostgresqlDatabase>(
    private val dataSourceFactory: DataSourceFactory,
    private val masterUrl: String,
) {
    private val lock = TimedLock()
    // Read on every tenant resolution, written under the lock when a database is first asked for: Weasel's
    // ImHashMap<string, T> (#27)
    private val databases = KeyLookup<String, T>()
    private val specification = DatabaseSpecification()

    /** Drop each database and create it again the first time it is asked for. */
    var dropAndRecreate: Boolean = false

    /** The timeout of `CREATE DATABASE` / `DROP DATABASE` (weasel#875). */
    var provisioningCommandTimeout: Duration = Migrator.DEFAULT_PROVISIONING_COMMAND_TIMEOUT

    fun allDatabases(): List<T> = databases.values()

    protected abstract fun buildDatabase(databaseName: String, dataSource: DataSource): T

    protected fun ownsDataSource(dataSource: DataSource): Boolean = dataSourceFactory.ownsDataSource(dataSource)

    /**
     * The database of that name, created on the server when it is not there (or dropped and recreated under
     * [dropAndRecreate]): Weasel's `FindOrCreateDatabase`. A `CREATE DATABASE` that loses a race with another process
     * is ignored; the database is there either way.
     */
    open fun findOrCreateDatabase(databaseName: String): T {
        databases.get(databaseName)?.let { return it }

        lock.lock(LOCK_TIMEOUT, "creating the database '$databaseName'").use { // sql-gate: a lock description, not SQL
            databases.get(databaseName)?.let { return it }

            dataSourceFactory.create(masterUrl).connection.use { conn ->
                if (dropAndRecreate) {
                    PostgresqlDatabases.killIdleSessions(conn, databaseName, provisioningCommandTimeout)
                    PostgresqlDatabases.dropDatabase(conn, databaseName, provisioningCommandTimeout)
                }

                if (dropAndRecreate || !PostgresqlDatabases.databaseExists(conn, databaseName)) {
                    try {
                        createDatabaseStatement(conn).use { it.execute(specification.toCreateDatabaseStatement(databaseName)) } // sql-gate: built from an Identifier
                    } catch (e: PSQLException) {
                        if (!isDuplicateDatabase(e)) throw e
                    }
                }
            }

            // Under the lock, so the database is built once
            return databases.computeIfAbsent(databaseName) { buildDatabase(it, dataSourceFactory.create(masterUrl, it)) }
        }
    }

    /** A statement for `CREATE DATABASE`, with the provisioning timeout rather than the connection's. */
    internal fun createDatabaseStatement(conn: Connection): Statement =
        conn.createStatement().also { PostgresqlMigrator.withProvisioningTimeout(it, provisioningCommandTimeout) }

    private companion object {
        val LOCK_TIMEOUT: Duration = Duration.ofSeconds(5)

        /** 42P04 duplicate_database, or a unique violation on pg_database's name index when two creates were simultaneous. */
        fun isDuplicateDatabase(e: PSQLException): Boolean =
            e.sqlState == "42P04" || (e.sqlState == "23505" && e.serverErrorMessage?.constraint == "pg_database_datname_index")
    }
}
