package critterstack.weasel.migrations

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.connections.DefaultDataSourceFactory
import critterstack.weasel.connections.JdbcUrls
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.MigrationLogger
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.tables.Table
import critterstack.weasel.testing.Db
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * The migrator/database area's test plumbing (#6): Weasel's `IntegrationContext` and `ConnectionSource`, reduced. Every
 * schema, database and role this area creates is prefixed `m6_`.
 */
object M6 {
    /** A JDBC URL for [database] on the test server (the `spike` database, or a lane's). */
    fun url(database: String = Db.database): String = JdbcUrls.withDatabase(Db.url(), database)

    /** A small Hikari pool on [database], as the tests' `NpgsqlDataSource.Create`. Close it. */
    fun dataSource(database: String = Db.database, extra: Map<String, String> = emptyMap(), maxPool: Int = 4): HikariDataSource {
        val cfg = HikariConfig()
        cfg.jdbcUrl = url(database)
        cfg.dataSourceProperties = Db.props(extra)
        cfg.maximumPoolSize = maxPool
        cfg.minimumIdle = 0
        cfg.connectionTimeout = 5_000
        cfg.initializationFailTimeout = -1
        return HikariDataSource(cfg)
    }

    /** A pool on an arbitrary JDBC URL, with the test credentials. */
    fun dataSourceFor(jdbcUrl: String, maxPool: Int = 4): HikariDataSource {
        val cfg = HikariConfig()
        cfg.jdbcUrl = jdbcUrl
        cfg.dataSourceProperties = Db.props()
        cfg.maximumPoolSize = maxPool
        cfg.minimumIdle = 0
        cfg.connectionTimeout = 5_000
        cfg.initializationFailTimeout = -1
        return HikariDataSource(cfg)
    }

    /** A factory building test pools, as `DefaultNpgsqlDataSourceFactory`. */
    fun factory(): DefaultDataSourceFactory = DefaultDataSourceFactory { dataSourceFor(it) }

    fun resetSchema(schema: String) = Db.connect().use { resetSchema(it, schema) }

    fun resetSchema(conn: Connection, schema: String) {
        val name = Identifier.of(schema)
        exec(conn, SqlText().append("drop schema if exists ").appendIdentifier(name).append(" cascade; create schema ").appendIdentifier(name).toString())
    }

    fun dropSchema(schema: String) = Db.connect().use {
        exec(it, SqlText().append("drop schema if exists ").appendIdentifier(Identifier.of(schema)).append(" cascade").toString())
    }

    fun exec(conn: Connection, sql: String) {
        conn.createStatement().use { it.execute(sql) } // sql-gate: SQL written by the test
    }

    fun tableExists(schema: String, table: String): Boolean =
        Db.scalarLong("select count(*) from information_schema.tables where table_schema = ? and table_name = ?", schema, table) == 1L

    fun columnExists(schema: String, table: String, column: String): Boolean =
        Db.scalarLong("select count(*) from information_schema.columns where table_schema = ? and table_name = ? and column_name = ?", schema, table, column) == 1L

    fun databaseExists(name: String): Boolean = Db.connect().use { PostgresqlDatabases.databaseExists(it, name) }

    /** Kill the sessions of [name] and drop it. */
    fun dropDatabase(name: String) = Db.connect().use {
        PostgresqlDatabases.killIdleSessions(it, name)
        PostgresqlDatabases.dropDatabase(it, name)
    }

    fun newDatabaseName(prefix: String): String = "m6_" + prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)

    fun rowCount(table: DbObjectName): Long = Db.scalarLong(SqlText().append("select count(*) from ").appendIdentifier(table).toString())
}

/**
 * A [Table] of [columns] (name to type), the first one its primary key: the tables this area's tests declare, written
 * the way Weasel's tests do (`AddColumn<int>("id").AsPrimaryKey()`).
 */
fun table(schema: String, name: String, vararg columns: Pair<String, String>): Table = table(DbObjectName(schema, name), *columns)

fun table(identifier: DbObjectName, vararg columns: Pair<String, String>): Table {
    val table = Table(identifier)
    columns.forEachIndexed { i, (column, type) ->
        val expression = table.addColumn(column, type)
        if (i == 0) expression.asPrimaryKey()
    }
    return table
}

/** Weasel's `NamedTable`: `id uuid` primary key and `name varchar`. */
fun namedTable(schema: String, name: String): Table = table(schema, name, "id" to "uuid", "name" to "varchar")

/** Weasel's `NamedTableFeature`. */
class NamedTableFeature(identifier: String, migrator: Migrator) : FeatureSchemaBase(identifier, migrator) {
    val tables = LinkedHashMap<String, Table>()

    fun addTable(schemaName: String, tableName: String): Table {
        val table = namedTable(schemaName, tableName)
        tables[table.identifier.qualifiedName] = table
        return table
    }

    override fun schemaObjects(): Iterable<SchemaObject> = tables.values
}

/** Weasel's `TestDatabaseWithTables`. Does not own its data source (the test closes it). */
class TestDatabaseWithTables @JvmOverloads constructor(
    autoCreate: AutoCreate,
    identifier: String,
    dataSource: DataSource,
    migrator: PostgresqlMigrator = PostgresqlMigrator(),
) : PostgresqlDatabase(MigrationLogger.DEFAULT, autoCreate, migrator, identifier, dataSource, false) {
    constructor(identifier: String, dataSource: DataSource) : this(AutoCreate.ALL, identifier, dataSource)

    private val featureMap = LinkedHashMap<String, NamedTableFeature>()

    fun feature(name: String): NamedTableFeature = featureMap.getOrPut(name) { NamedTableFeature(name, PostgresqlMigrator()) }

    override fun buildFeatureSchemas(): List<FeatureSchema> = featureMap.values.toList()
}
