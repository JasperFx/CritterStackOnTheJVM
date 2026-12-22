package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.MigrationLogger
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Weasel.Postgresql.Tests `Migrations/releasing_connection_pools` (weasel#356): releasing a database's pool closes its
 * idle connections on the server, and the database stays usable. The backends are tagged with an application name.
 */
class releasing_connection_pools {
    private val theApplicationName = "m6_356_" + UUID.randomUUID().toString().substring(0, 8)
    private val theDataSource = M6.dataSource(extra = mapOf("ApplicationName" to theApplicationName))
    private val theDatabase = TestDatabaseWithTables("pool_release", theDataSource)

    @AfterEach
    fun tearDown() = theDataSource.close()

    @Test
    fun releasing_the_pool_closes_the_idle_connections_on_the_server() {
        openAndReturnConnections(3)
        assertEquals(3, countServerConnections())
        theDatabase.releaseConnectionPool()
        waitForServerConnectionsToReach(0)
    }

    /** A database on a plain connection source (no pool of its own) releases through the migrator without failing. */
    @Test
    fun a_connection_string_database_releases_through_the_migrator() {
        val database = object : DatabaseBase(MigrationLogger.DEFAULT, AutoCreate.ALL, PostgresqlMigrator(), "pool_release",
            ConnectionSource { Db.connect(extra = mapOf("ApplicationName" to theApplicationName)) }) {
            override fun buildFeatureSchemas(): List<FeatureSchema> = emptyList()
            override fun describe() = DatabaseDescriptor(engine = PostgresqlDatabase.ENGINE_NAME, serverName = "localhost", databaseName = "weasel_testing")
        }
        database.createConnection().close()
        assertDoesNotThrow { database.releaseConnectionPool() }
        database.assertConnectivity()
    }

    @Test
    fun the_database_is_still_usable_after_releasing_its_pool() {
        openAndReturnConnections(1)
        theDatabase.releaseConnectionPool()
        theDatabase.assertConnectivity()
    }

    private fun openAndReturnConnections(count: Int) {
        val connections = List(count) { theDataSource.connection }
        connections.forEach { it.close() }
    }

    private fun countServerConnections(): Long =
        Db.scalarLong("select count(*) from pg_stat_activity where application_name = ?", theApplicationName)

    private fun waitForServerConnectionsToReach(expected: Long) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (countServerConnections() == expected) return
            Thread.sleep(100)
        }
        assertEquals(expected, countServerConnections())
    }
}
