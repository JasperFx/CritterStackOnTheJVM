package net.jasperfx.weasel.connections

import java.util.Properties
import javax.sql.DataSource

/**
 * HikariCP is OPTIONAL (#10). `weasel` needs only `javax.sql.DataSource`: any pool works, and a framework (Spring Boot,
 * Quarkus/Agroal) brings its own. Hikari is declared as the `hikari` optional feature of `weasel`
 * (`compileOnly`-equivalent, published as optional), so nobody inherits it.
 *
 * This object is the plain-Java convenience that uses it when it is on the classpath, and the one place the library
 * touches Hikari's types: every method here checks [available] first and reaches Hikari only through [HikariAccess],
 * which is never loaded without it.
 */
object HikariDataSources {
    private const val HIKARI = "com.zaxxer.hikari.HikariDataSource"

    /** Whether HikariCP is on the classpath. */
    @JvmStatic
    val available: Boolean = try {
        Class.forName(HIKARI, false, HikariDataSources::class.java.classLoader); true
    } catch (_: Throwable) {
        false
    }

    /**
     * A HikariCP pool for [jdbcUrl], with [driverProperties] passed to the driver (user, password, pgJDBC settings) and
     * Hikari's defaults otherwise. Needs `com.zaxxer:HikariCP` on the classpath. Close it when done.
     */
    @JvmStatic
    fun create(jdbcUrl: String, driverProperties: Properties): DataSource {
        require()
        return HikariAccess.create(jdbcUrl, driverProperties)
    }

    /** A [DataSourceFactory] that builds one HikariCP pool per URL with [driverProperties], and closes them on close. */
    @JvmStatic
    fun factory(driverProperties: Properties): DefaultDataSourceFactory {
        require()
        return DefaultDataSourceFactory { url -> HikariAccess.create(url, driverProperties) }
    }

    /** True when [dataSource] is a HikariCP pool that has been closed; false for anything else. */
    @JvmStatic
    fun isClosedPool(dataSource: DataSource): Boolean = available && HikariAccess.isClosed(dataSource)

    /** Evict the idle connections of [dataSource] if it is a HikariCP pool; false when it is not one. */
    @JvmStatic
    fun softEvict(dataSource: DataSource): Boolean = available && HikariAccess.softEvict(dataSource)

    /** The JDBC URL of [dataSource] if it is a HikariCP pool, else null. */
    @JvmStatic
    fun jdbcUrlOf(dataSource: DataSource): String? = if (available) HikariAccess.jdbcUrl(dataSource) else null

    private fun require() {
        check(available) { "HikariCP is not on the classpath: add com.zaxxer:HikariCP (weasel declares it as an optional feature), or pass any javax.sql.DataSource" }
    }
}

/** Every reference to Hikari's types. Loaded only after [HikariDataSources.available] said Hikari is present. */
private object HikariAccess {
    fun create(jdbcUrl: String, driverProperties: Properties): DataSource {
        val cfg = com.zaxxer.hikari.HikariConfig()
        cfg.jdbcUrl = jdbcUrl
        cfg.dataSourceProperties = driverProperties
        return com.zaxxer.hikari.HikariDataSource(cfg)
    }

    private fun unwrap(dataSource: DataSource): com.zaxxer.hikari.HikariDataSource? =
        if (dataSource is com.zaxxer.hikari.HikariDataSource) dataSource
        else try {
            if (dataSource.isWrapperFor(com.zaxxer.hikari.HikariDataSource::class.java)) dataSource.unwrap(com.zaxxer.hikari.HikariDataSource::class.java) else null
        } catch (_: Exception) {
            null
        }

    fun isClosed(dataSource: DataSource): Boolean = unwrap(dataSource)?.isClosed ?: false

    fun softEvict(dataSource: DataSource): Boolean {
        val hikari = unwrap(dataSource) ?: return false
        if (!hikari.isClosed) hikari.hikariPoolMXBean?.softEvictConnections()
        return true
    }

    fun jdbcUrl(dataSource: DataSource): String? = unwrap(dataSource)?.jdbcUrl
}
