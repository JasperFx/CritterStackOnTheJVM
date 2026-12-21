package critterstack.weasel.tenancy

import critterstack.weasel.DbObjectName
import critterstack.weasel.SqlText
import critterstack.weasel.connections.JdbcUrls
import critterstack.weasel.schema.CreationStyle
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SqlFormatting
import critterstack.weasel.tables.Table

/** Where a tenant stands in the master table: Weasel's `MasterTenantStatus`. */
enum class MasterTenantStatus { UNKNOWN, DISABLED, ENABLED }

/** One read of a tenant's row: Weasel's `MasterTenantLookup`. The connection string only when enabled. */
data class MasterTenantLookup(val status: MasterTenantStatus, val connectionString: String?)

/** A tenant resolved to its database, or why not: Weasel's `MasterTenantResolution<TDatabase>`. */
data class MasterTenantResolution<D : Any>(val status: MasterTenantStatus, val database: D?)

/** How many databases a tenancy spans: JasperFx's `DatabaseCardinality`, the value master-table tenancy reports. */
enum class DatabaseCardinality { NONE, SINGLE, STATIC_MULTIPLE, DYNAMIC_MULTIPLE }

/** A tenant id the store does not know (or refuses): JasperFx's `UnknownTenantIdException`. */
open class UnknownTenantIdException(val tenantId: String) : RuntimeException("Unknown tenant id $tenantId")

/** A tenant that is known but disabled: JasperFx's `DisabledTenantException`. */
class DisabledTenantException(tenantId: String) : UnknownTenantIdException(tenantId)

/**
 * The SQL a store's master tenant table speaks: Weasel's `IMasterTenantTableDialect`. Statements use positional `?`
 * parameters, documented per method; the table is a [DbObjectName] written with `appendIdentifier`. Every tenant id
 * and connection string is a bound parameter.
 */
interface MasterTenantTableDialect {
    /** The table, as SQL will name it. */
    fun qualifiedTableName(schemaName: String, tableName: String): DbObjectName

    /** DDL creating the schema and the table if they do not exist. */
    fun createControlTable(schemaName: String, tableName: String, qualifiedTableName: DbObjectName): String

    /** `tenant_id, connection_string` of every enabled tenant. */
    fun selectEnabledTenants(qualifiedTableName: DbObjectName): String

    /** `tenant_id` of every disabled tenant. */
    fun selectDisabledTenantIds(qualifiedTableName: DbObjectName): String

    /** The connection string of the enabled tenant `?1`. */
    fun selectConnectionString(qualifiedTableName: DbObjectName): String

    /**
     * `connection_string, disabled` of tenant `?1` in one read, or null when the dialect has no such read (the base
     * then reads twice): weasel#809.
     */
    fun selectTenantRow(qualifiedTableName: DbObjectName): String? = null

    /** Insert tenant `?1` with connection `?2`; on conflict set only the connection string (disabled stays as it is). */
    fun upsertTenant(qualifiedTableName: DbObjectName): String

    /** Delete tenant `?1`. */
    fun deleteTenant(qualifiedTableName: DbObjectName): String

    fun deleteAllTenants(qualifiedTableName: DbObjectName): String

    /** Set tenant `?1` disabled or enabled. */
    fun setTenantDisabled(qualifiedTableName: DbObjectName, disabled: Boolean): String
}

/**
 * Marten's master tenant table, `mt_tenant_databases (tenant_id, connection_string, disabled)`: Weasel's
 * `PostgresqlMasterTenantTableDialect`. The layout is Marten's exactly.
 */
open class PostgresqlMasterTenantTableDialect : MasterTenantTableDialect {
    override fun qualifiedTableName(schemaName: String, tableName: String): DbObjectName = DbObjectName(schemaName, tableName)

    override fun createControlTable(schemaName: String, tableName: String, qualifiedTableName: DbObjectName): String {
        val migrator = PostgresqlMigrator(SqlFormatting.CONCISE, CreationStyle.CREATE_IF_NOT_EXISTS)
        val writer = SqlText().append("create schema if not exists ").appendIdentifier(critterstack.weasel.Identifier.of(critterstack.weasel.schema.SchemaUtils.unquote(schemaName)))
            .append(";").appendLine()
        buildControlTable(schemaName, tableName).writeCreateStatement(migrator, writer)
        return writer.toString()
    }

    override fun selectEnabledTenants(qualifiedTableName: DbObjectName): String =
        SqlText().append("select tenant_id, connection_string from ").appendIdentifier(qualifiedTableName).append(" where disabled = false").toString()

    override fun selectDisabledTenantIds(qualifiedTableName: DbObjectName): String =
        SqlText().append("select tenant_id from ").appendIdentifier(qualifiedTableName).append(" where disabled = true").toString()

    override fun selectConnectionString(qualifiedTableName: DbObjectName): String =
        SqlText().append("select connection_string from ").appendIdentifier(qualifiedTableName).append(" where tenant_id = ? and disabled = false").toString()

    override fun selectTenantRow(qualifiedTableName: DbObjectName): String? =
        SqlText().append("select connection_string, disabled from ").appendIdentifier(qualifiedTableName).append(" where tenant_id = ?").toString()

    override fun upsertTenant(qualifiedTableName: DbObjectName): String =
        SqlText().append("insert into ").appendIdentifier(qualifiedTableName).append(" (tenant_id, connection_string) values (?, ?) ")
            .append("on conflict (tenant_id) do update set connection_string = excluded.connection_string").toString()

    override fun deleteTenant(qualifiedTableName: DbObjectName): String =
        SqlText().append("delete from ").appendIdentifier(qualifiedTableName).append(" where tenant_id = ?").toString()

    override fun deleteAllTenants(qualifiedTableName: DbObjectName): String =
        SqlText().append("delete from ").appendIdentifier(qualifiedTableName).toString()

    override fun setTenantDisabled(qualifiedTableName: DbObjectName, disabled: Boolean): String =
        if (disabled) SqlText().append("update ").appendIdentifier(qualifiedTableName).append(" set disabled = true where tenant_id = ?").toString()
        else SqlText().append("update ").appendIdentifier(qualifiedTableName).append(" set disabled = false where tenant_id = ?").toString()

    companion object {
        const val DEFAULT_TABLE_NAME: String = "mt_tenant_databases"
        const val TENANT_ID_COLUMN: String = "tenant_id"
        const val CONNECTION_STRING_COLUMN: String = "connection_string"
        const val DISABLED_COLUMN: String = "disabled"

        @JvmField
        val INSTANCE: PostgresqlMasterTenantTableDialect = PostgresqlMasterTenantTableDialect()

        /** The table Marten registers for migration: Weasel's `BuildControlTable`. */
        @JvmStatic
        fun buildControlTable(schemaName: String, tableName: String): Table {
            val table = Table(DbObjectName(schemaName, tableName))
            table.addColumn(TENANT_ID_COLUMN, "varchar").asPrimaryKey()
            table.addColumn(CONNECTION_STRING_COLUMN, "varchar").notNull()
            table.addColumn(DISABLED_COLUMN, "boolean").defaultValueByExpression("false").notNull()
            return table
        }

        /**
         * Add `ApplicationName` to a PostgreSQL JDBC URL that does not set one: Weasel's provider
         * `AddApplicationNameToConnectionString`. Anything that is not a JDBC URL is handed back unchanged.
         */
        @JvmStatic
        fun addApplicationName(connectionString: String, applicationName: String): String {
            if (!connectionString.startsWith("jdbc:postgresql:")) return connectionString
            val parsed = runCatching { JdbcUrls.parse(connectionString) }.getOrNull() ?: return connectionString
            if (parsed.properties.keys.any { it.equals("ApplicationName", ignoreCase = true) }) return connectionString
            val encoded = java.net.URLEncoder.encode(applicationName, Charsets.UTF_8)
            return connectionString + (if (connectionString.contains('?')) "&" else "?") + "ApplicationName=" + encoded
        }
    }
}
