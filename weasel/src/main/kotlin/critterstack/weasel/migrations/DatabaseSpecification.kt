package critterstack.weasel.migrations

import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import java.sql.Connection
import java.time.Duration

/**
 * How a database is created: Weasel's `DatabaseSpecification`. The database, owner and tablespace are names
 * ([Identifier]); encoding and locales are escaped literals; the connection limit is a number.
 */
class DatabaseSpecification {
    var encoding: String? = null
    var owner: String? = null
    var connectionLimit: Int? = null
    var lcCollate: String? = null
    var lcType: String? = null
    var tableSpace: String? = null

    fun toCreateDatabaseStatement(databaseName: String): String {
        val sql = SqlText().append("CREATE DATABASE ").appendIdentifier(Identifier.of(databaseName))
        val withs = ArrayList<(SqlText) -> Unit>()
        encoding?.let { v -> withs += { it.append(" ENCODING = ").appendEscapedLiteral(v) } }
        owner?.let { v -> withs += { it.append(" OWNER = ").appendIdentifier(Identifier.of(v)) } }
        connectionLimit?.let { v -> withs += { it.append(" CONNECTION LIMIT = ").appendNumber(v.toLong()) } }
        lcCollate?.let { v -> withs += { it.append(" LC_COLLATE = ").appendEscapedLiteral(v) } }
        lcType?.let { v -> withs += { it.append(" LC_CTYPE = ").appendEscapedLiteral(v) } }
        tableSpace?.let { v -> withs += { it.append(" TABLESPACE = ").appendIdentifier(Identifier.of(v)) } }
        if (withs.isNotEmpty()) sql.append(" WITH")
        for (w in withs) w(sql)
        return sql.toString()
    }

    /** Run the `CREATE DATABASE` on [conn] under the provisioning timeout (weasel#875): Weasel's `BuildDatabase`. */
    @JvmOverloads
    fun buildDatabase(conn: Connection, databaseName: String, commandTimeout: Duration = Migrator.DEFAULT_PROVISIONING_COMMAND_TIMEOUT) {
        conn.createStatement().use { st ->
            PostgresqlMigrator.withProvisioningTimeout(st, commandTimeout)
            st.execute(toCreateDatabaseStatement(databaseName)) // sql-gate: built from an Identifier by SqlText
        }
    }
}

/**
 * Server-level database operations: Weasel's `CommandExtensions` (`DatabaseExists`, `AllDatabaseNames`,
 * `KillIdleSessions`, `DropDatabase`). The database name is a parameter where it is a value, and an [Identifier] where
 * it is a name (Weasel wrote `DROP DATABASE` with the bare name).
 */
object PostgresqlDatabases {
    @JvmStatic
    fun databaseExists(conn: Connection, databaseName: String): Boolean =
        conn.prepareStatement("SELECT datname FROM pg_database where datname = ?").use { ps ->
            ps.setString(1, databaseName)
            ps.executeQuery().use { it.next() }
        }

    @JvmStatic
    fun allDatabaseNames(conn: Connection): List<String> =
        conn.createStatement().use { st -> st.executeQuery("SELECT datname FROM pg_database").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }

    /** Terminate every other session connected to [databaseName]. */
    @JvmStatic
    @JvmOverloads
    fun killIdleSessions(conn: Connection, databaseName: String, provisioningTimeout: Duration = Migrator.DEFAULT_PROVISIONING_COMMAND_TIMEOUT) {
        conn.prepareStatement(
            "SELECT pg_terminate_backend(pg_stat_activity.pid) FROM pg_stat_activity WHERE pg_stat_activity.datname = ? AND pid <> pg_backend_pid()",
        ).use { ps ->
            PostgresqlMigrator.withProvisioningTimeout(ps, provisioningTimeout)
            ps.setString(1, databaseName)
            ps.execute()
        }
    }

    @JvmStatic
    @JvmOverloads
    fun dropDatabase(conn: Connection, databaseName: String, provisioningTimeout: Duration = Migrator.DEFAULT_PROVISIONING_COMMAND_TIMEOUT) {
        conn.createStatement().use { st ->
            PostgresqlMigrator.withProvisioningTimeout(st, provisioningTimeout)
            st.execute(dropDatabaseStatement(databaseName)) // sql-gate: built from an Identifier by SqlText
        }
    }

    @JvmStatic
    fun dropDatabaseStatement(databaseName: String): String =
        SqlText().append("DROP DATABASE IF EXISTS ").appendIdentifier(Identifier.of(databaseName)).toString()
}
