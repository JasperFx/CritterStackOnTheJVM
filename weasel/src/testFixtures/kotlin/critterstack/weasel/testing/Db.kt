package critterstack.weasel.testing

import critterstack.weasel.*

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties

/**
 * Connections for the spike. `docker compose up -d` first.
 *  direct : localhost:15432 (PostgreSQL latest), proxied : localhost:16432 through Toxiproxy ("pg").
 *  -Dspike.pg=15 switches both to the PostgreSQL 15 pair (15433 / 16433).
 *  The database is `spike`, or the name in SPIKE_DATABASE: Bobcat's JVM lanes hand each lane its own database there.
 */
object Db {
    private val pg15 = System.getProperty("spike.pg") == "15"
    val directPort = if (pg15) 15433 else 15432
    val proxiedPort = if (pg15) 16433 else 16432
    val proxyName = if (pg15) "pg15" else "pg"
    val container = if (pg15) "spike-pg15" else "spike-pg"
    val database: String = System.getenv("SPIKE_DATABASE")?.takeIf { it.isNotBlank() } ?: "spike"
    /** The Compose network the spike containers share: named in docker-compose.yml, or the name in SPIKE_DOCKER_NETWORK. */
    val network: String = System.getenv("SPIKE_DOCKER_NETWORK")?.takeIf { it.isNotBlank() } ?: "critterstack-spikes"

    fun url(proxied: Boolean = false) = "jdbc:postgresql://localhost:${if (proxied) proxiedPort else directPort}/$database"

    /** The plan's starting properties. Extra ones override. */
    fun props(extra: Map<String, String> = emptyMap()): Properties = Properties().apply {
        setProperty("user", "postgres"); setProperty("password", "postgres")
        setProperty("autosave", "never")
        setProperty("binaryTransfer", "true")
        setProperty("binaryTransferEnable", "UUID_ARRAY")
        setProperty("tcpKeepAlive", "true")
        setProperty("socketTimeout", "30")
        extra.forEach { (k, v) -> setProperty(k, v) }
    }

    fun connect(proxied: Boolean = false, extra: Map<String, String> = emptyMap()): Connection =
        DriverManager.getConnection(url(proxied), props(extra))

    fun dataSource(proxied: Boolean = false, maxPool: Int = 4, extra: Map<String, String> = emptyMap(), connectionTimeoutMs: Long = 2_000): HikariDataSource {
        val cfg = HikariConfig()
        cfg.jdbcUrl = url(proxied)
        cfg.dataSourceProperties = props(extra)
        cfg.maximumPoolSize = maxPool
        cfg.minimumIdle = 0
        cfg.connectionTimeout = connectionTimeoutMs
        cfg.validationTimeout = 1_000
        cfg.initializationFailTimeout = -1
        return HikariDataSource(cfg)
    }

    @Volatile private var schemaReady = false

    /** Rebuild the schema (idempotent drop/create). */
    fun resetSchema() {
        val sql = Db::class.java.getResource("/spike-schema.sql")!!.readText()
        connect().use { c -> c.createStatement().use { it.execute(sql) } }
        schemaReady = true
    }

    fun ensureSchema() { if (!schemaReady) resetSchema() }

    /** A single bigint. Values go in as `?` parameters, never into the text (issue #1). */
    fun scalarLong(sql: String, vararg parameters: Any?): Long = connect().use { c ->
        c.prepareStatement(sql).use { ps -> bind(c, ps, parameters); ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) } }
    }

    /** Run SQL written in a test. With no parameters it may be a script of several statements. */
    fun exec(sql: String, vararg parameters: Any?) = connect().use { c -> execOn(c, sql, *parameters) }

    /** Run one statement on [conn], values bound as `?` parameters. */
    fun execOn(conn: Connection, sql: String, vararg parameters: Any?): Boolean =
        if (parameters.isEmpty()) conn.createStatement().use { it.execute(sql) }
        else conn.prepareStatement(sql).use { ps -> bind(conn, ps, parameters); ps.execute() }

    /** Bind in order: null as untyped, an array as a SQL array of its element type, anything else with setObject. */
    fun bind(conn: Connection, ps: java.sql.PreparedStatement, parameters: Array<out Any?>) {
        parameters.forEachIndexed { i, p ->
            when (p) {
                null -> ps.setNull(i + 1, java.sql.Types.OTHER)
                is Array<*> -> ps.setArray(i + 1, conn.createArrayOf(sqlArrayType(p), p))
                is Collection<*> -> ps.setArray(i + 1, conn.createArrayOf(sqlArrayType(p.toTypedArray()), p.toTypedArray()))
                else -> ps.setObject(i + 1, p)
            }
        }
    }

    private fun sqlArrayType(values: Array<*>): String = when (values.firstOrNull { it != null }) {
        is java.util.UUID -> "uuid"
        is Long, is Int -> "bigint"
        else -> "text"
    }

    fun docker(vararg args: String): String {
        val p = ProcessBuilder(listOf("docker") + args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out
    }
}
