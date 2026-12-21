package critterstack.weasel.migrations

import com.zaxxer.hikari.HikariDataSource
import critterstack.weasel.DbObjectName
import critterstack.weasel.connections.JdbcUrls
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.MigrationLogger
import critterstack.weasel.schema.Migrator
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaExistenceCheck
import critterstack.weasel.schema.SchemaObject
import critterstack.weasel.schema.SchemaObjects
import javax.sql.DataSource

/**
 * A PostgreSQL database behind a [DataSource]: Weasel's `PostgresqlDatabase`. Closing it closes the data source only
 * when it owns it ([ownsDataSource]).
 */
abstract class PostgresqlDatabase @JvmOverloads constructor(
    logger: MigrationLogger,
    autoCreate: AutoCreate,
    migrator: Migrator,
    identifier: String,
    val dataSource: DataSource,
    val ownsDataSource: Boolean = true,
) : DatabaseBase(logger, autoCreate, migrator, identifier, ConnectionSource { dataSource.connection }), AutoCloseable {

    init {
        val descriptor = describe()
        id = DatabaseId(descriptor.serverName, descriptor.databaseName)
    }

    /**
     * Engine, server (the first host of a multi-host URL), database, subject and identifier, plus the URL's properties
     * with anything sensitive left out: Weasel's `Describe`.
     */
    override fun describe(): DatabaseDescriptor {
        val url = JdbcUrls.of(dataSource)?.let { runCatching { JdbcUrls.parse(it) }.getOrNull() }
        val descriptor = DatabaseDescriptor(
            engine = ENGINE_NAME,
            serverName = url?.serverName ?: "",
            databaseName = url?.database ?: "",
            subject = javaClass.name,
            identifier = identifier,
        )
        descriptor.tenantIds += tenantIds
        if (url != null) {
            for ((name, value) in url.properties) {
                if (SENSITIVE.any { name.contains(it, ignoreCase = true) }) continue
                descriptor.properties += DescriptorProperty(name, value)
            }
        }
        return descriptor
    }

    override fun possiblyCheckForSchemas(objects: List<SchemaObject>): List<SchemaObject> = SchemaExistenceCheck.withSchemaCheck(objects)

    /** The tables of the configured schemas that exist: Weasel's `SchemaTables`. */
    fun schemaTables(): List<DbObjectName> = createConnection().use { SchemaObjects.existingTables(it, null, allSchemaNames()) }

    /** Evict the data source's idle connections: Weasel clears its `NpgsqlDataSource`. */
    override fun releaseConnectionPool() {
        val hikari = runCatching { dataSource.unwrap(HikariDataSource::class.java) }.getOrNull()
        if (hikari != null) {
            if (!hikari.isClosed) hikari.hikariPoolMXBean?.softEvictConnections()
        } else if (migrator is PostgresqlMigrator) {
            migrator.releaseConnectionPool(dataSource)
        }
    }

    /** Close the data source when this database owns it; a shared one is left alone. */
    override fun close() {
        if (ownsDataSource) (dataSource as? AutoCloseable)?.close()
    }

    companion object {
        /** JasperFx's `PostgresqlProvider.EngineName`. */
        const val ENGINE_NAME: String = "PostgreSQL"

        private val SENSITIVE = listOf("password", "certificate", "sslkey", "sslcert", "sslpassword", "sslrootcert")
    }
}

/**
 * A database to which tables are added without subclassing: Weasel's `DatabaseWithTables`. Holds any schema object
 * (Weasel's `ITable`), so a test or a tool can register its own.
 */
class DatabaseWithTables @JvmOverloads constructor(
    identifier: String,
    dataSource: DataSource,
    autoCreate: AutoCreate = AutoCreate.ALL,
    ownsDataSource: Boolean = true,
) : PostgresqlDatabase(MigrationLogger.DEFAULT, autoCreate, PostgresqlMigrator(), identifier, dataSource, ownsDataSource) {
    private val tableList = ArrayList<SchemaObject>()

    val tables: List<SchemaObject> get() = tableList

    /** A new table: Weasel's `AddTable(DbObjectName)`. */
    fun addTable(identifier: DbObjectName): critterstack.weasel.tables.Table =
        critterstack.weasel.tables.Table(identifier).also { tableList += it }

    /** Register an object built elsewhere: Weasel's `AddTable(ITable)`. */
    fun addTable(table: SchemaObject) {
        tableList += table
    }

    override fun buildFeatureSchemas(): List<FeatureSchema> = listOf(TableFeatureSchema(migrator, tableList))

    private class TableFeatureSchema(migrator: Migrator, private val tables: List<SchemaObject>) : FeatureSchemaBase("Tables", migrator) {
        override val storageType: Class<*> get() = DatabaseWithTables::class.java
        override fun schemaObjects(): Iterable<SchemaObject> = tables
    }
}
