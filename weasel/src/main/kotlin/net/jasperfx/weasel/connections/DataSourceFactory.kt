package net.jasperfx.weasel.connections

import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * Builds the data source for a JDBC URL: Weasel's `INpgsqlDataSourceFactory`. A JDBC URL plays the part of Npgsql's
 * connection string; credentials and driver properties come from the factory's builder.
 */
interface DataSourceFactory {
    fun create(jdbcUrl: String): DataSource

    /** Whether this factory built [dataSource], and so whoever asked for it may close it. */
    fun ownsDataSource(dataSource: DataSource): Boolean = true

    /** The data source of database [databaseName] on the server of [masterUrl]: Weasel's `Create(master, databaseName)`. */
    fun create(masterUrl: String, databaseName: String): DataSource = create(JdbcUrls.withDatabase(masterUrl, databaseName))
}

/**
 * One data source per JDBC URL, built once by [builder] and cached: Weasel's `DefaultNpgsqlDataSourceFactory`. Closing
 * the factory closes every data source it built.
 */
open class DefaultDataSourceFactory(private val builder: java.util.function.Function<String, DataSource>) : DataSourceFactory, AutoCloseable {
    // A ConcurrentHashMap on purpose (#27): computeIfAbsent builds each pool exactly once, which a swapped immutable
    // map cannot promise, and nothing reads this per operation.
    private val dataSources = ConcurrentHashMap<String, DataSource>()

    override fun create(jdbcUrl: String): DataSource = dataSources.computeIfAbsent(jdbcUrl) { builder.apply(it) }

    override fun close() {
        val all = dataSources.values.toList()
        dataSources.clear()
        for (ds in all) (ds as? AutoCloseable)?.close()
    }
}

/**
 * Hands back [dataSource] for its own URL and builds the rest: Weasel's `SingleNpgsqlDataSourceFactory`. It does not own
 * the data source it was given.
 */
class SingleDataSourceFactory(
    builder: java.util.function.Function<String, DataSource>,
    private val dataSourceUrl: String,
    private val dataSource: DataSource,
) : DefaultDataSourceFactory(builder) {
    override fun create(jdbcUrl: String): DataSource = if (jdbcUrl == dataSourceUrl) dataSource else super.create(jdbcUrl)

    override fun ownsDataSource(dataSource: DataSource): Boolean = dataSource !== this.dataSource && super.ownsDataSource(dataSource)
}
