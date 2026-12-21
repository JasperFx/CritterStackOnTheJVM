package critterstack.weasel.migrations

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import critterstack.weasel.CommandBuilder
import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.connections.DefaultDataSourceFactory
import critterstack.weasel.connections.JdbcUrls
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.IntrospectionResults
import critterstack.weasel.schema.MigrationLogger
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.ProvisioningSchemaObject
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaObjectDelta
import critterstack.weasel.schema.SchemaObjectDeltaWithReason
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.schema.SimpleSchemaObjectDelta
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
 * A table that reads itself back from `information_schema.columns`: the stand-in for Weasel's `Table` in this area's
 * tests until the table delta lands (another area of #6). Columns are `name` + PostgreSQL `udt_name` (`uuid`,
 * `varchar`, `int4`, `text`); the first is the primary key. Missing columns are an UPDATE (`ADD COLUMN`); a column of
 * another type, or one the database has that is not configured, is INVALID.
 */
class TestTable(override val identifier: DbObjectName) : SchemaObject {
    constructor(schema: String, name: String) : this(DbObjectName(schema, name))

    val columns = LinkedHashMap<String, String>()

    fun addColumn(name: String, udtName: String = "varchar"): TestTable {
        columns[name] = udtName
        return this
    }

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        writer.append("CREATE TABLE IF NOT EXISTS ").appendIdentifier(identifier).append(" (")
        columns.entries.forEachIndexed { i, (name, type) ->
            if (i > 0) writer.append(", ")
            writer.appendIdentifier(Identifier.of(name)).append(" ").appendFragment(type)
            if (i == 0) writer.append(" PRIMARY KEY")
        }
        writer.append(");").appendLine()
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        writer.append("DROP TABLE IF EXISTS ").appendIdentifier(identifier).append(" CASCADE;").appendLine()
    }

    override fun configureQueryCommand(builder: CommandBuilder) {
        builder.append("select column_name, udt_name from information_schema.columns where table_schema = ")
            .appendParameter(identifier.schema.value).append(" and table_name = ").appendParameter(identifier.name.value)
            .append(" order by ordinal_position")
    }

    override fun createDelta(results: IntrospectionResults): SchemaObjectDelta {
        val existing = LinkedHashMap<String, String>()
        results.next().use { rs -> while (rs.next()) existing[rs.getString(1)] = rs.getString(2) }
        if (existing.isEmpty()) return SimpleSchemaObjectDelta(this, SchemaPatchDifference.CREATE)

        val wrongType = columns.filter { (name, type) -> existing[name] != null && existing[name] != type }.keys
        val extra = existing.keys - columns.keys
        if (wrongType.isNotEmpty() || extra.isNotEmpty()) {
            return Delta(this, SchemaPatchDifference.INVALID, emptyList(), "columns ${wrongType + extra} cannot be altered in place")
        }
        val missing = columns.keys.filter { it !in existing }
        return Delta(this, if (missing.isEmpty()) SchemaPatchDifference.NONE else SchemaPatchDifference.UPDATE, missing, null)
    }

    override fun toString(): String = "TestTable: " + identifier.sql

    private class Delta(
        val table: TestTable,
        override val difference: SchemaPatchDifference,
        val missing: List<String>,
        override val invalidReason: String?,
    ) : SchemaObjectDeltaWithReason {
        override val schemaObject: SchemaObject get() = table

        override fun writeUpdate(migrator: Migrator, writer: SqlText) {
            for (column in missing) {
                writer.append("ALTER TABLE ").appendIdentifier(table.identifier).append(" ADD COLUMN ").appendIdentifier(Identifier.of(column))
                    .append(" ").appendFragment(table.columns.getValue(column)).append(";").appendLine()
            }
        }

        override fun writeRollback(migrator: Migrator, writer: SqlText) {
            for (column in missing) {
                writer.append("ALTER TABLE ").appendIdentifier(table.identifier).append(" DROP COLUMN ").appendIdentifier(Identifier.of(column)).append(";").appendLine()
            }
        }

        override fun writeRestorationOfPreviousState(migrator: Migrator, writer: SqlText) {}

        override fun toString(): String = "${table.identifier.qualifiedName}: $difference"
    }
}

/** An extension, existence only: the stand-in for Weasel's `Extension` (the low-level objects area of #6). */
class TestExtension(private val name: String) : ProvisioningSchemaObject {
    override val identifier: DbObjectName = DbObjectName("public", name)

    override fun writeCreateStatement(migrator: Migrator, writer: SqlText) {
        writer.append("CREATE EXTENSION IF NOT EXISTS ").appendIdentifier(Identifier.of(name)).append(";").appendLine()
    }

    override fun writeDropStatement(migrator: Migrator, writer: SqlText) {
        writer.append("DROP EXTENSION IF EXISTS ").appendIdentifier(Identifier.of(name)).append(";").appendLine()
    }

    override fun configureQueryCommand(builder: CommandBuilder) {
        builder.append("select count(*) from pg_extension where extname = ").appendParameter(name)
    }

    override fun createDelta(results: IntrospectionResults): SchemaObjectDelta {
        val exists = results.next().use { rs -> rs.next() && rs.getLong(1) > 0 }
        return SimpleSchemaObjectDelta(this, if (exists) SchemaPatchDifference.NONE else SchemaPatchDifference.CREATE)
    }

    override fun allNames(): List<DbObjectName> = emptyList()
}

/** Weasel's `NamedTable`: `id uuid` primary key and `name varchar`. */
fun namedTable(schema: String, name: String): TestTable = TestTable(schema, name).addColumn("id", "uuid").addColumn("name", "varchar")

/** Weasel's `NamedTableFeature`. */
class NamedTableFeature(identifier: String, migrator: Migrator) : FeatureSchemaBase(identifier, migrator) {
    val tables = LinkedHashMap<String, TestTable>()

    fun addTable(schemaName: String, tableName: String): TestTable {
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
