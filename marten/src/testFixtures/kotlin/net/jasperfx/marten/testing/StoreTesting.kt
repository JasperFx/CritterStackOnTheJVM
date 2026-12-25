package net.jasperfx.marten.testing

import net.jasperfx.events.StreamIdentity
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.TestDatabase
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.testing.Db
import java.io.PrintWriter
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Types
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * A [DataSource] for store tests (#32): one new connection each time, to the spike database or another on the same
 * server, with pgJDBC's `options` startup parameter. By default the session gets `idle_in_transaction_session_timeout`,
 * which the store's startup check asks for; the test databases do not set it for the role, and must not (the
 * disruptive tests and other lanes share them).
 */
class TestDataSource @JvmOverloads constructor(
    private val database: String = Db.database,
    private val extra: Map<String, String> = WITH_SESSION_TIMEOUT,
) : DataSource {
    /** Connections handed out so far: a store that should open none can be checked. */
    val opened = AtomicInteger()

    override fun getConnection(): Connection {
        opened.incrementAndGet()
        return DriverManager.getConnection(Db.url().substringBeforeLast('/') + "/" + database, Db.props(extra))
    }

    override fun getConnection(username: String?, password: String?): Connection = connection
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(out: PrintWriter?) {}
    override fun setLoginTimeout(seconds: Int) {}
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): Logger = Logger.getLogger("store-tests")
    override fun <T : Any?> unwrap(iface: Class<T>): T = throw SQLException("not a wrapper")
    override fun isWrapperFor(iface: Class<*>?): Boolean = false

    companion object {
        /** The server ends a session that sits idle in a transaction for a minute. */
        @JvmField val WITH_SESSION_TIMEOUT: Map<String, String> = mapOf("options" to "-c idle_in_transaction_session_timeout=60000")

        /** Neither timeout: what a database with PostgreSQL's defaults gives a store. */
        @JvmField val WITHOUT_TIMEOUTS: Map<String, String> = emptyMap()
    }
}

/**
 * The test database of this repository's own tests, for the helpers of `marten-test` (#35): the Compose database, or
 * the lane's own where `SPIKE_DATABASE` names one, on PostgreSQL latest or 15 as `-Dspike.pg` says. Found through
 * `META-INF/services/net.jasperfx.marten.test.TestDatabase` in these fixtures.
 */
class LaneTestDatabase : TestDatabase {
    override fun dataSource(): DataSource = TestDataSource()
}

/** A [DataSource] that refuses to connect: for what a store must do without a database. */
object NoDatabase : DataSource {
    override fun getConnection(): Connection = throw SQLException("this test's store must not open a connection")
    override fun getConnection(username: String?, password: String?): Connection = connection
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(out: PrintWriter?) {}
    override fun setLoginTimeout(seconds: Int) {}
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): Logger = Logger.getLogger("store-tests")
    override fun <T : Any?> unwrap(iface: Class<T>): T = throw SQLException("not a wrapper")
    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}

/** Database plumbing for store tests (#32). */
object StoreTesting {
    /** True when the table or sequence [name] exists in [schema]. */
    @JvmStatic
    fun relationExists(dataSource: DataSource, schema: String, name: String): Boolean = dataSource.connection.use { conn ->
        conn.prepareStatement("select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relname = ?").use { ps ->
            ps.setString(1, schema)
            ps.setString(2, name)
            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) > 0 }
        }
    }

    /** The names of the `mt_` tables, sequences and functions in [schema], sorted. */
    @JvmStatic
    fun martenObjects(dataSource: DataSource, schema: String): List<String> = dataSource.connection.use { conn ->
        val names = ArrayList<String>()
        conn.prepareStatement(
            "select c.relname from pg_class c join pg_namespace n on n.oid = c.relnamespace where n.nspname = ? and c.relkind in ('r', 'p', 'S') and c.relname like 'mt\\_%' " +
                "union select p.proname from pg_proc p join pg_namespace n on n.oid = p.pronamespace where n.nspname = ? and p.proname like 'mt\\_%' order by 1",
        ).use { ps ->
            ps.setString(1, schema)
            ps.setString(2, schema)
            ps.executeQuery().use { rs -> while (rs.next()) names += rs.getString(1) }
        }
        names
    }

    /** One bigint from SQL written in a test, values bound as parameters. */
    @JvmStatic
    fun scalarLong(dataSource: DataSource, sql: String, vararg parameters: Any?): Long = dataSource.connection.use { conn ->
        conn.prepareStatement(sql).use { ps ->
            Db.bind(conn, ps, parameters)
            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
    }

    /**
     * Append [count] events to [stream] (a `UUID` or a `String`, as the store identifies streams) through the store's
     * own `mt_quick_append_events`, as a .NET Marten store calls it, and return the stream's new version. A seed for
     * the tests of the store-level calls (cleaning, statistics, two stores): it needs no session and no event type,
     * and writes under any tenant, which `session.events`, the store's own append, does not do yet.
     */
    @JvmStatic
    @JvmOverloads
    fun appendEvents(options: StoreOptions, stream: Any, count: Int, tenantId: String = "*DEFAULT*"): Long {
        val events = options.events
        require((stream is UUID) == (events.streamIdentity == StreamIdentity.AS_GUID)) { "the stream id's type does not match the store's stream identity" }
        val function = DbObjectName(Identifier.of(events.databaseSchemaName), Identifier.of("mt_quick_append_events"))
        val sql = SqlText()
        sql.append("select ").appendIdentifier(function).append("(?, ?, ?, ?, ?::varchar[], ?::varchar[], ?::jsonb[], null::bytea[]")
        val metadata = events.metadata
        if (metadata.causationIdEnabled) sql.append(", ?::varchar[]")
        if (metadata.correlationIdEnabled) sql.append(", ?::varchar[]")
        if (metadata.headersEnabled) sql.append(", ?::jsonb[]")
        if (metadata.userNameEnabled) sql.append(", ?::varchar[]")
        sql.append(", ?::timestamptz[], ?)")

        val now = OffsetDateTime.now().toString()
        return options.dataSource.connection.use { conn ->
            conn.prepareStatement(sql.toString()).use { ps -> // sql-gate: text written by SqlText from an Identifier and literals
                var i = 1
                if (stream is UUID) ps.setObject(i++, stream) else ps.setString(i++, stream as String)
                ps.setString(i++, "test_stream")
                ps.setString(i++, tenantId)
                ps.setArray(i++, conn.createArrayOf("uuid", Array<Any>(count) { UUID.randomUUID() }))
                ps.setArray(i++, conn.createArrayOf("text", Array<Any>(count) { "something_happened" }))
                ps.setArray(i++, conn.createArrayOf("text", Array<Any>(count) { "tests.SomethingHappened" }))
                ps.setArray(i++, conn.createArrayOf("text", Array<Any>(count) { n -> "{\"n\": " + n + "}" }))
                if (metadata.causationIdEnabled) ps.setArray(i++, conn.createArrayOf("text", Array<Any>(count) { "cause" }))
                if (metadata.correlationIdEnabled) ps.setArray(i++, conn.createArrayOf("text", Array<Any>(count) { "correlation" }))
                if (metadata.headersEnabled) ps.setArray(i++, conn.createArrayOf("text", Array<Any>(count) { "{\"h\": 1}" }))
                if (metadata.userNameEnabled) ps.setArray(i++, conn.createArrayOf("text", Array<Any>(count) { "someone" }))
                ps.setArray(i++, conn.createArrayOf("text", Array<Any>(count) { now }))
                ps.setNull(i, Types.BIGINT)
                ps.executeQuery().use { rs ->
                    rs.next()
                    @Suppress("UNCHECKED_CAST")
                    (rs.getArray(1).array as Array<Any>)[0] as Long
                }
            }
        }
    }
}
