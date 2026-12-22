package net.jasperfx.weasel.tenancy

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.AutoCreate
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.sql.DataSource
import kotlin.concurrent.withLock

/** Weasel's `MasterTableTenancyOptions<T>`: where the control table lives and how tenants' connections are corrected. */
class MasterTableTenancyOptions {
    /** Tenants written into the control table the first time it is read. */
    val seedDatabases: MutableMap<String, String> = LinkedHashMap()

    /** The control-plane database's JDBC URL, when no [dataSource] is supplied. */
    var connectionString: String? = null

    /** The control-plane data source. Supplied, it stays the caller's: the tenancy never closes it. */
    var dataSource: DataSource? = null

    var schemaName: String = "public"

    /** Added to each tenant's connection (a JDBC URL's `ApplicationName`), never to the stored value. */
    var applicationName: String? = "CritterStack"

    /** What may be created: the control table is created only when this allows it (default CREATE_OR_UPDATE). */
    var autoCreate: AutoCreate? = null

    /** How [applicationName] is added to a connection value: the provider's rule (PostgreSQL's by default). */
    var addApplicationName: (String, String) -> String = PostgresqlMasterTenantTableDialect::addApplicationName

    fun registerSeed(tenantId: String, connectionString: String): MasterTableTenancyOptions {
        seedDatabases[tenantId] = connectionString
        return this
    }

    /** [connectionString] with the application name added. */
    fun correctConnectionString(connectionString: String): String {
        val name = applicationName
        return if (name.isNullOrEmpty()) connectionString else addApplicationName(connectionString, name)
    }
}

/** Weasel's `IMasterTableMultiTenancy`: the host-level convenience surface. */
interface MasterTableMultiTenancy {
    fun tryAddTenantDatabaseRecords(tenantId: String, connectionString: String): Boolean
    fun clearAllDatabaseRecords(): Boolean
}

/**
 * Database-per-tenant tenancy driven by a master table (weasel#567): Weasel's `MasterTableTenancyBase<TDatabase,
 * TDataSource>`. Provisions the control table on first use (unless [MasterTableTenancyOptions.autoCreate] is NONE),
 * caches one database per enabled tenant, and keeps the cache in step with the table: a build evicts tenants another
 * node removed or disabled, and re-pointing a tenant closes the database it replaced.
 *
 * One blocking path: Weasel's synchronous resolution (weasel#838 / #850), which exists to avoid sync-over-async, is
 * the same call as [resolveTenant] here. The JasperFx `IDynamicTenantSource` members are plain methods ([find],
 * [refresh], [allActive], [addTenant] …) until core has the tenancy contracts.
 */
abstract class MasterTableTenancyBase<D : Any> @JvmOverloads constructor(
    val options: MasterTableTenancyOptions,
    val tableName: String,
    protected val dialect: MasterTenantTableDialect,
    private val tenantIdIgnoreCase: Boolean = false,
) : MasterTableMultiTenancy, AutoCloseable {
    private class TenantEntry<D>(val connectionString: String, val database: D)

    // A ConcurrentHashMap on purpose (#27), as Weasel's ConcurrentDictionary: compute() builds, replaces and evicts a
    // tenant's database atomically per key, so each is built once and closed once.
    private val databases = ConcurrentHashMap<String, TenantEntry<D>>()
    private val ownsDataSource: Boolean
    private val dataSourceFactory: () -> DataSource
    private val dataSourceLock = Any()
    private val provisioning = ReentrantLock()

    @Volatile private var dataSource: DataSource? = null
    @Volatile private var controlTableProvisioned = false
    @Volatile private var seeded = false

    val qualifiedTableName: DbObjectName

    init {
        require(tableName.isNotBlank()) { "The table name cannot be blank" }
        qualifiedTableName = dialect.qualifiedTableName(options.schemaName, tableName)
        val supplied = options.dataSource
        val url = options.connectionString
        if (supplied != null) {
            ownsDataSource = false
            dataSourceFactory = { supplied }
        } else if (!url.isNullOrBlank()) {
            ownsDataSource = true
            dataSourceFactory = { buildDataSource(options.correctConnectionString(url)) }
        } else {
            throw IllegalArgumentException("Master table tenancy needs either a DataSource or a connection string for the control-plane database.")
        }
    }

    /** The control-plane data source, built on first use when the tenancy owns it. */
    protected val masterDataSource: DataSource
        get() = dataSource ?: synchronized(dataSourceLock) { dataSource ?: dataSourceFactory().also { dataSource = it } }

    val cardinality: DatabaseCardinality get() = DatabaseCardinality.DYNAMIC_MULTIPLE

    protected open val effectiveAutoCreate: AutoCreate get() = options.autoCreate ?: AutoCreate.CREATE_OR_UPDATE

    protected abstract fun buildDataSource(connectionString: String): DataSource

    protected abstract fun buildDatabase(tenantId: String, connectionString: String): D

    /** A store's tenant id rule (case, style); every entry point applies it. Identity by default. */
    protected open fun correctTenantId(tenantId: String): String = tenantId

    /** Close a database this tenancy no longer routes to. */
    protected open fun disposeDatabase(database: D) {
        (database as? AutoCloseable)?.close()
    }

    /** Every control-plane call goes through here: the seam for a store's retry or resilience policy. */
    protected open fun <T> execute(operation: () -> T): T = operation()

    private fun key(tenantId: String) = if (tenantIdIgnoreCase) tenantId.lowercase() else tenantId

    // -------------------------------------------------------------------------------------------------- reads

    /**
     * Every enabled tenant's database, the cache brought in step with the table: Weasel's `BuildDatabasesAsync`. A
     * tenant whose connection string changed is rebuilt (the old database closed); a cached tenant no longer enabled is
     * handed to [evictStaleTenant], unless it was re-cached while the table was read.
     */
    fun buildDatabases(): List<D> {
        ensureControlTable()
        seedDatabases()

        val cachedBeforeRead = HashMap(databases)
        val rows = execute {
            masterDataSource.connection.use { conn ->
                conn.prepareStatement(dialect.selectEnabledTenants(qualifiedTableName)).use { ps ->
                    ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) } }
                }
            }
        }

        val enabled = HashSet<String>()
        for ((rawTenantId, rawConnectionString) in rows) {
            val tenantId = correctTenantId(rawTenantId)
            val connectionString = options.correctConnectionString(rawConnectionString)
            enabled += key(tenantId)
            var replaced: D? = null
            databases.compute(key(tenantId)) { _, existing ->
                if (existing != null && existing.connectionString == connectionString) existing
                else {
                    replaced = existing?.database
                    TenantEntry(connectionString, buildDatabase(tenantId, connectionString))
                }
            }
            replaced?.let { disposeDatabase(it) }
        }

        for ((tenantKey, entry) in cachedBeforeRead) {
            if (tenantKey in enabled) continue
            if (databases[tenantKey] === entry) evictStaleTenant(tenantKey, entry.database)
        }

        return allDatabases()
    }

    /** A cached tenant the table no longer enables: evicted and closed by default (weasel#757). */
    protected open fun evictStaleTenant(tenantId: String, database: D) {
        val entry = databases[key(tenantId)] ?: return
        if (entry.database === database && databases.remove(key(tenantId), entry)) disposeDatabase(database)
    }

    /** Drop a tenant from the cache and close its database, leaving its record: Weasel's `EvictTenantAsync`. */
    protected fun evictTenant(tenantId: String): Boolean = evict(correctTenantId(tenantId))

    fun allDatabases(): List<D> = databases.values.map { it.database }

    fun allTenantIds(): List<String> = databases.keys.toList()

    /** The tenant's database, from the cache or the table; null for an unknown or disabled tenant. */
    fun tryFindDatabase(tenantId: String): D? {
        val id = correctTenantId(tenantId)
        databases[key(id)]?.let { return it.database }
        val connectionString = lookupConnectionString(id) ?: return null
        return databases.computeIfAbsent(key(id)) { TenantEntry(connectionString, buildDatabase(id, connectionString)) }.database
    }

    /** The cached database only. */
    fun findCachedDatabase(tenantId: String): D? = databases[key(correctTenantId(tenantId))]?.database

    /** An enabled tenant's connection string, corrected; null otherwise. */
    fun lookupConnectionString(tenantId: String): String? {
        val id = correctTenantId(tenantId)
        ensureControlTable()
        val value = execute {
            masterDataSource.connection.use { conn ->
                conn.prepareStatement(dialect.selectConnectionString(qualifiedTableName)).use { ps ->
                    ps.setString(1, id)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
                }
            }
        }
        return if (value.isNullOrEmpty()) null else options.correctConnectionString(value)
    }

    /**
     * Unknown, disabled or enabled (with its connection string) in one read when the dialect has the row read, else
     * two: Weasel's `LookupTenantAsync` (weasel#809).
     */
    fun lookupTenant(tenantId: String): MasterTenantLookup {
        val id = correctTenantId(tenantId)
        ensureControlTable()
        val sql = dialect.selectTenantRow(qualifiedTableName) ?: return lookupTenantWithoutRowRead(id)
        val row = execute { masterDataSource.connection.use { readTenantRow(it, sql, id) } }
        return toLookup(row)
    }

    private fun readTenantRow(conn: Connection, sql: String, tenantId: String): Triple<Boolean, String?, Boolean> =
        conn.prepareStatement(sql).use { ps ->
            ps.setString(1, tenantId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) Triple(false, null, false)
                else {
                    val value = rs.getString(1)
                    val flag = rs.getObject(2)?.let { toBoolean(it) } ?: false
                    Triple(true, value, flag)
                }
            }
        }

    private fun toBoolean(value: Any): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toLong() != 0L
        else -> value.toString().equals("true", ignoreCase = true) || value.toString() == "1"
    }

    private fun toLookup(row: Triple<Boolean, String?, Boolean>): MasterTenantLookup {
        val (found, connectionString, disabled) = row
        return when {
            !found -> MasterTenantLookup(MasterTenantStatus.UNKNOWN, null)
            disabled -> MasterTenantLookup(MasterTenantStatus.DISABLED, null)
            connectionString.isNullOrEmpty() -> MasterTenantLookup(MasterTenantStatus.UNKNOWN, null)
            else -> MasterTenantLookup(MasterTenantStatus.ENABLED, options.correctConnectionString(connectionString))
        }
    }

    private fun lookupTenantWithoutRowRead(tenantId: String): MasterTenantLookup {
        lookupConnectionString(tenantId)?.let { return MasterTenantLookup(MasterTenantStatus.ENABLED, it) }
        val disabled = allDisabled().any { key(correctTenantId(it)) == key(tenantId) }
        return MasterTenantLookup(if (disabled) MasterTenantStatus.DISABLED else MasterTenantStatus.UNKNOWN, null)
    }

    /** The tenant's database and why there is none: Weasel's `ResolveTenantAsync` (and its synchronous twin). */
    fun resolveTenant(tenantId: String): MasterTenantResolution<D> {
        val id = correctTenantId(tenantId)
        databases[key(id)]?.let { return MasterTenantResolution(MasterTenantStatus.ENABLED, it.database) }
        val lookup = lookupTenant(id)
        if (lookup.status != MasterTenantStatus.ENABLED) return MasterTenantResolution(lookup.status, null)
        val connectionString = lookup.connectionString!!
        val database = databases.computeIfAbsent(key(id)) { TenantEntry(connectionString, buildDatabase(id, connectionString)) }.database
        return MasterTenantResolution(MasterTenantStatus.ENABLED, database)
    }

    /** The exception for a tenant there is nothing to route to: unknown, by default, even when it is disabled. */
    protected open fun createTenantRefusal(tenantId: String, status: MasterTenantStatus): UnknownTenantIdException = UnknownTenantIdException(tenantId)

    fun allDisabled(): List<String> {
        ensureControlTable()
        return execute {
            masterDataSource.connection.use { conn ->
                conn.prepareStatement(dialect.selectDisabledTenantIds(qualifiedTableName)).use { ps ->
                    ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
                }
            }
        }
    }

    // -------------------------------------------------------------------------------------------------- writes

    /** Record the tenant (an upsert of its connection string) and cache it; a replaced database is closed. */
    fun addDatabaseRecord(tenantId: String, connectionString: String) {
        require(tenantId.isNotBlank()) { "The tenant id cannot be blank" }
        require(connectionString.isNotBlank()) { "The connection string cannot be blank" }
        val id = correctTenantId(tenantId)
        ensureControlTable()
        execute { update(dialect.upsertTenant(qualifiedTableName), id, connectionString) }

        val corrected = options.correctConnectionString(connectionString)
        var replaced: D? = null
        databases.compute(key(id)) { _, existing ->
            replaced = existing?.database
            TenantEntry(corrected, buildDatabase(id, corrected))
        }
        replaced?.let { disposeDatabase(it) }
    }

    fun deleteDatabaseRecord(tenantId: String) {
        require(tenantId.isNotBlank()) { "The tenant id cannot be blank" }
        val id = correctTenantId(tenantId)
        ensureControlTable()
        evict(id)
        execute { update(dialect.deleteTenant(qualifiedTableName), id) }
    }

    /** Delete every record and empty the cache. Always true (Weasel's host surface reports whether it applied). */
    override fun clearAllDatabaseRecords(): Boolean {
        ensureControlTable()
        for (tenantKey in databases.keys.toList()) evictKey(tenantKey)
        execute { update(dialect.deleteAllTenants(qualifiedTableName)) }
        return true
    }

    fun disableTenant(tenantId: String) {
        require(tenantId.isNotBlank()) { "The tenant id cannot be blank" }
        val id = correctTenantId(tenantId)
        ensureControlTable()
        execute { update(dialect.setTenantDisabled(qualifiedTableName, true), id) }
        evict(id)
    }

    fun enableTenant(tenantId: String) {
        require(tenantId.isNotBlank()) { "The tenant id cannot be blank" }
        val id = correctTenantId(tenantId)
        ensureControlTable()
        execute { update(dialect.setTenantDisabled(qualifiedTableName, false), id) }
    }

    /** Create the control table once per instance, unless auto-create is NONE: Weasel's `ProvisionControlTableAsync`. */
    protected open fun provisionControlTable() {
        if (controlTableProvisioned) return
        if (effectiveAutoCreate == AutoCreate.NONE) {
            controlTableProvisioned = true
            return
        }
        provisioning.withLock {
            if (controlTableProvisioned) return
            execute {
                masterDataSource.connection.use { conn ->
                    conn.createStatement().use { it.execute(dialect.createControlTable(options.schemaName, tableName, qualifiedTableName)) } // sql-gate: DDL from the store's dialect
                }
            }
            controlTableProvisioned = true
        }
    }

    private fun ensureControlTable() = provisionControlTable()

    /** Write the seed tenants once: Weasel's `SeedDatabasesAsync`. */
    protected open fun seedDatabases() {
        if (seeded || options.seedDatabases.isEmpty()) return
        for ((tenantId, value) in options.seedDatabases) {
            execute { update(dialect.upsertTenant(qualifiedTableName), correctTenantId(tenantId), value) }
        }
        seeded = true
    }

    private fun update(sql: String, vararg parameters: String) {
        masterDataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { ps ->
                parameters.forEachIndexed { i, p -> ps.setString(i + 1, p) }
                ps.executeUpdate()
            }
        }
    }

    private fun evict(tenantId: String): Boolean = evictKey(key(tenantId))

    private fun evictKey(tenantKey: String): Boolean {
        val entry = databases.remove(tenantKey) ?: return false
        disposeDatabase(entry.database)
        return true
    }

    // ------------------------------------------------------------------ JasperFx's dynamic tenant source, as methods

    /** The enabled tenant's connection string, or [createTenantRefusal]: `ITenantedSource.FindAsync`. */
    fun find(tenantId: String): String {
        val lookup = lookupTenant(tenantId)
        return lookup.connectionString ?: throw createTenantRefusal(correctTenantId(tenantId), lookup.status)
    }

    /** `ITenantedSource.RefreshAsync`: [buildDatabases]. */
    fun refresh() {
        buildDatabases()
    }

    /** The cached tenant ids, never a connection string: `ITenantedSource.AllActive`. */
    fun allActive(): List<String> = allTenantIds()

    /** Each cached tenant assigned to itself: `ITenantedSource.AllActiveByTenant`. */
    fun allActiveByTenant(): List<Pair<String, String>> = databases.keys.map { it to it }

    /** `IDynamicTenantSource.AddTenantAsync(tenantId, value)`. */
    fun addTenant(tenantId: String, connectionValue: String) = addDatabaseRecord(tenantId, connectionValue)

    /** Automatic assignment needs a pool of databases, which master-table tenancy does not have. */
    fun addTenant(tenantId: String): Unit =
        throw UnsupportedOperationException("Master table tenancy cannot assign tenant $tenantId a database; supply its connection string")

    fun removeTenant(tenantId: String) = deleteDatabaseRecord(tenantId)

    override fun tryAddTenantDatabaseRecords(tenantId: String, connectionString: String): Boolean {
        addDatabaseRecord(tenantId, connectionString)
        return true
    }

    /** Close every cached database, and the control-plane data source when the tenancy built it. */
    override fun close() {
        for (entry in databases.values) disposeDatabase(entry.database)
        databases.clear()
        if (ownsDataSource) (dataSource as? AutoCloseable)?.close()
    }
}
