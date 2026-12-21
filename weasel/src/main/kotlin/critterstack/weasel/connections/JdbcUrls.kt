package critterstack.weasel.connections

import com.zaxxer.hikari.HikariDataSource
import javax.sql.DataSource

/** A PostgreSQL JDBC URL taken apart: `jdbc:postgresql://host[:port][,host[:port]]/database[?properties]`. */
data class JdbcUrl(val hosts: List<String>, val database: String, val properties: Map<String, String>) {
    /** The first host, without its port: Weasel's `ParsePostgresHost`. */
    val serverName: String get() = hosts.firstOrNull()?.let { hostOf(it) } ?: ""

    private fun hostOf(hostAndPort: String): String {
        if (hostAndPort.startsWith("[")) return hostAndPort.substringBefore("]").removePrefix("[")
        return hostAndPort.substringBefore(":")
    }
}

/** PostgreSQL JDBC URLs: the stand-in for Npgsql's connection string builder. */
object JdbcUrls {
    private const val PREFIX = "jdbc:postgresql://"

    @JvmStatic
    fun parse(url: String): JdbcUrl {
        require(url.startsWith(PREFIX)) { "Not a PostgreSQL JDBC URL" }
        val rest = url.substring(PREFIX.length)
        val query = rest.substringAfter('?', "")
        val path = rest.substringBefore('?')
        val hosts = path.substringBefore('/').split(',').filter { it.isNotEmpty() }
        val database = if (path.contains('/')) path.substringAfter('/') else ""
        val properties = LinkedHashMap<String, String>()
        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                properties[decode(pair.substringBefore('='))] = decode(pair.substringAfter('=', ""))
            }
        }
        return JdbcUrl(hosts, decode(database), properties)
    }

    /** The same server, another database: Npgsql's `builder.Database = name`. */
    @JvmStatic
    fun withDatabase(url: String, databaseName: String): String {
        val rest = url.substring(PREFIX.length)
        val query = rest.substringAfter('?', "")
        val hosts = rest.substringBefore('?').substringBefore('/')
        val encoded = java.net.URLEncoder.encode(databaseName, Charsets.UTF_8).replace("+", "%20")
        return PREFIX + hosts + "/" + encoded + if (query.isEmpty()) "" else "?$query"
    }

    /** The JDBC URL a data source connects with, when it says: Hikari's, or pgJDBC's own data sources'. */
    @JvmStatic
    fun of(dataSource: DataSource): String? {
        runCatching { dataSource.unwrap(HikariDataSource::class.java) }.getOrNull()?.let { return it.jdbcUrl }
        runCatching { dataSource.unwrap(org.postgresql.ds.common.BaseDataSource::class.java) }.getOrNull()?.let { return it.getUrl() }
        return null
    }

    private fun decode(text: String): String = java.net.URLDecoder.decode(text, Charsets.UTF_8)
}
