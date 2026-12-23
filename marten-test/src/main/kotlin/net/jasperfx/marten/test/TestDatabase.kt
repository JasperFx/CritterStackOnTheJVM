package net.jasperfx.marten.test

import net.jasperfx.weasel.schema.SchemaUtils
import java.io.PrintWriter
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.ServiceLoader
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * Where the test helpers find their database: what Marten's `ConnectionSource` is to Marten.Testing. A helper never
 * names a host, a port or a database itself. [current] answers, in this order:
 *
 * 1. the one [TestDatabase] the test classpath provides through [ServiceLoader] (a file
 *    `META-INF/services/net.jasperfx.marten.test.TestDatabase` naming the application's class): the way to hand the
 *    helpers a pool, a Testcontainers container or a lane database;
 * 2. the environment: a JDBC URL in `MARTEN_TEST_DATABASE_URL`, with `MARTEN_TEST_DATABASE_USER` and
 *    `MARTEN_TEST_DATABASE_PASSWORD` where the URL does not carry them.
 *
 * With neither, it throws and says so. A fixture or a context may also be given a data source of its own
 * ([StoreFixture.dataSource]).
 */
fun interface TestDatabase {
    /** The data source the helpers build their stores on. Called once per store. */
    fun dataSource(): DataSource

    companion object {
        const val URL_VARIABLE: String = "MARTEN_TEST_DATABASE_URL"
        const val USER_VARIABLE: String = "MARTEN_TEST_DATABASE_USER"
        const val PASSWORD_VARIABLE: String = "MARTEN_TEST_DATABASE_PASSWORD"

        private val found: TestDatabase by lazy { discover(System.getenv()) }

        /** The test run's database: see [TestDatabase]. Looked up once per JVM. */
        @JvmStatic
        fun current(): TestDatabase = found

        /** A test database over a data source the caller built. */
        @JvmStatic
        fun of(dataSource: DataSource): TestDatabase = TestDatabase { dataSource }

        /**
         * A test database from a JDBC URL, as a Testcontainers container gives one
         * (`TestDatabase.of(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())`). Every connection
         * is a new one, with `idle_in_transaction_session_timeout` set for the session, which the store's startup
         * check asks for; a URL that carries its own `options` is left as it is.
         */
        @JvmStatic
        fun of(jdbcUrl: String, user: String?, password: String?): TestDatabase {
            val dataSource = JdbcUrlDataSource(jdbcUrl, user, password)
            return TestDatabase { dataSource }
        }

        /** The database [environment] names, or null when it names none. */
        @JvmStatic
        fun fromEnvironment(environment: Map<String, String>): TestDatabase? {
            val url = environment[URL_VARIABLE]?.takeIf { it.isNotBlank() } ?: return null
            return of(url, environment[USER_VARIABLE]?.takeIf { it.isNotEmpty() }, environment[PASSWORD_VARIABLE]?.takeIf { it.isNotEmpty() })
        }

        internal fun discover(environment: Map<String, String>): TestDatabase {
            val provided = ServiceLoader.load(TestDatabase::class.java).toList()
            if (provided.size > 1) throw IllegalStateException(
                "More than one TestDatabase is on the test classpath: " + provided.joinToString { it.javaClass.name } + ". Keep one.")
            return provided.singleOrNull() ?: fromEnvironment(environment) ?: throw IllegalStateException(
                "No test database: provide a net.jasperfx.marten.test.TestDatabase through META-INF/services, " +
                    "or set $URL_VARIABLE (a JDBC URL), with $USER_VARIABLE and $PASSWORD_VARIABLE where the URL does not carry them.")
        }
    }
}

/** Schema names for tests, and dropping one. */
object TestSchemas {
    /** PostgreSQL's limit on a name, in characters. */
    private const val MAX_LENGTH = 63

    /** [schemaName], refused when it is blank or `public`: a helper never works in `public`. */
    @JvmStatic
    fun checked(schemaName: String): String {
        require(schemaName.isNotBlank()) { "a test store needs a schema name" }
        require(!schemaName.equals("public", ignoreCase = true)) { "a test store never works in the public schema: give it a schema of its own" }
        return schemaName
    }

    /**
     * The schema a test class's own store lives in: its simple name in lower case, anything but a letter, a digit or
     * `_` written as `_`, cut to PostgreSQL's 63 characters. Marten's `GetType().Name.ToLower().Sanitize()`.
     */
    @JvmStatic
    fun forClass(testClass: Class<*>): String {
        val simple = testClass.simpleName.ifEmpty { testClass.name.substringAfterLast('.') }
        val sanitized = StringBuilder(simple.length)
        for (ch in simple.lowercase()) sanitized.append(if (ch in 'a'..'z' || ch in '0'..'9' || ch == '_') ch else '_')
        if (sanitized.isEmpty() || sanitized[0] in '0'..'9') sanitized.insert(0, '_')
        return checked(sanitized.take(MAX_LENGTH).toString())
    }

    /** `drop schema if exists … cascade`, on a connection of its own. */
    @JvmStatic
    fun drop(dataSource: DataSource, schemaName: String) {
        SchemaUtils.dropSchema(dataSource, checked(schemaName))
    }
}

/** One new connection per call, from a JDBC URL. Not a pool: a test's store opens few connections. */
internal class JdbcUrlDataSource(private val url: String, user: String?, password: String?) : DataSource {
    private val properties = Properties().apply {
        if (user != null) setProperty("user", user)
        if (password != null) setProperty("password", password)
        if (!url.contains("options=")) setProperty("options", "-c idle_in_transaction_session_timeout=60000")
    }

    override fun getConnection(): Connection = DriverManager.getConnection(url, properties)
    override fun getConnection(username: String?, password: String?): Connection = connection
    override fun getLogWriter(): PrintWriter? = null
    override fun setLogWriter(out: PrintWriter?) {}
    override fun setLoginTimeout(seconds: Int) {}
    override fun getLoginTimeout(): Int = 0
    override fun getParentLogger(): Logger = Logger.getLogger("marten-test")
    override fun <T : Any?> unwrap(iface: Class<T>): T = throw SQLException("not a wrapper")
    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}
