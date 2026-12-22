package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.Extension
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SchemaMigration
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.schema.SimpleSchemaObjectDelta
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.postgresql.util.PSQLException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Weasel.Postgresql.Tests `Migrations/provisioning_command_timeout` (weasel#875). JDBC has no connection-wide command
 * timeout, so "a one-second connection" has no direct counterpart: the provisioning timeout is the statement's query
 * timeout. The slow statements are slowed by a second session holding what they wait for, on this test's own database.
 */
class provisioning_command_timeout {
    private val created = ArrayList<String>()
    private val factory = M6.factory()

    @AfterEach
    fun tearDown() {
        factory.close()
        for (name in created) M6.dropDatabase(name)
    }

    private fun newDatabaseName(): String = M6.newDatabaseName("provisioning").also { created += it }

    private fun createOnServer(name: String) = Db.connect().use { DatabaseSpecification().buildDatabase(it, name) }

    @ParameterizedTest
    @CsvSource("1,120,120", "300,120,300", "0,120,0", "1,0,0", "1,1.5,2")
    fun provisioning_timeout_only_ever_lengthens_the_command_timeout(connectionTimeoutSeconds: Int, provisioningSeconds: Double, expected: Int) {
        val provisioning = Duration.ofMillis((provisioningSeconds * 1000).toLong())
        assertEquals(expected, PostgresqlMigrator.provisioningTimeoutSeconds(connectionTimeoutSeconds, provisioning))
        Db.connect().use { conn ->
            conn.createStatement().use { st ->
                st.queryTimeout = connectionTimeoutSeconds
                PostgresqlMigrator.withProvisioningTimeout(st, provisioning)
                if (connectionTimeoutSeconds != 0) assertEquals(expected, st.queryTimeout)
            }
        }
    }

    /** Weasel's `Timeout.InfiniteTimeSpan` is a negative duration here. */
    @Test
    fun an_infinite_provisioning_timeout_means_no_limit() {
        Db.connect().use { conn ->
            conn.createStatement().use { st ->
                st.queryTimeout = 1
                assertEquals(0, PostgresqlMigrator.withProvisioningTimeout(st, Duration.ofMillis(-1)).queryTimeout)
            }
        }
    }

    @Test
    fun the_default_is_two_minutes() {
        assertEquals(Duration.ofMinutes(2), PostgresqlMigrator().provisioningCommandTimeout)
        assertEquals(Duration.ofMinutes(2), TestDatabases(factory).provisioningCommandTimeout)
    }

    @Test
    fun the_collection_gives_only_its_provisioning_statements_the_longer_timeout() {
        val databases = TestDatabases(factory)
        Db.connect().use { conn ->
            databases.createDatabaseStatement(conn).use { assertEquals(120, it.queryTimeout) }
            databases.provisioningCommandTimeout = Duration.ofSeconds(30)
            databases.createDatabaseStatement(conn).use { assertEquals(30, it.queryTimeout) }
            conn.createStatement().use { assertEquals(0, it.queryTimeout) }
        }
    }

    @Test
    fun find_or_create_provisions_a_database_under_a_one_second_command_timeout() {
        val name = newDatabaseName()
        TestDatabases(factory).findOrCreateDatabase(name)
        assertTrue(M6.databaseExists(name))
    }

    @Test
    fun drop_and_recreate_waits_out_a_drop_that_takes_longer_than_the_command_timeout() {
        val name = newDatabaseName()
        createOnServer(name)
        val databases = TestDatabases(factory).apply { dropAndRecreate = true }
        val elapsed = whileTheDatabaseRowIsLocked(name) { databases.findOrCreateDatabase(name) }
        assertTrue(elapsed > Duration.ofSeconds(1))
        assertTrue(M6.databaseExists(name))
    }

    @Test
    fun the_same_slow_drop_times_out_with_a_one_second_provisioning_timeout() {
        val name = newDatabaseName()
        createOnServer(name)
        val databases = TestDatabases(factory).apply {
            dropAndRecreate = true
            provisioningCommandTimeout = Duration.ofSeconds(1)
        }
        whileTheDatabaseRowIsLocked(name) {
            val ex = assertThrows<PSQLException> { databases.findOrCreateDatabase(name) }
            assertEquals("57014", ex.sqlState) // query_canceled: the JDBC query timeout
        }
    }

    @Test
    fun an_extension_install_waits_longer_than_the_command_timeout() {
        val name = newDatabaseName()
        createOnServer(name)
        val elapsed = whileTheExtensionIsBeingInstalledElsewhere(name) { installExtension(PostgresqlMigrator(), name) }
        assertTrue(elapsed > Duration.ofSeconds(1))
    }

    @Test
    fun the_same_extension_install_times_out_with_a_one_second_provisioning_timeout() {
        val name = newDatabaseName()
        createOnServer(name)
        val migrator = PostgresqlMigrator().apply { provisioningCommandTimeout = Duration.ofSeconds(1) }
        whileTheExtensionIsBeingInstalledElsewhere(name) {
            val ex = assertThrows<PSQLException> { installExtension(migrator, name) }
            assertEquals("57014", ex.sqlState)
        }
    }

    @Test
    fun an_extension_install_is_its_own_provisioning_command_and_the_rest_are_not() {
        val things = table("provisioning", "things", "id" to "integer")
        val others = table("provisioning", "others", "id" to "integer")
        val migration = SchemaMigration(listOf(
            SimpleSchemaObjectDelta(things, SchemaPatchDifference.CREATE),
            SimpleSchemaObjectDelta(Extension("ltree"), SchemaPatchDifference.CREATE),
            SimpleSchemaObjectDelta(others, SchemaPatchDifference.CREATE),
        ))

        val commands = PostgresqlMigrator().buildMigrationCommands(migration, AutoCreate.CREATE_OR_UPDATE)

        val provisioning = commands.filter { it.provisioning }
        assertEquals(1, provisioning.size)
        assertEquals("CREATE EXTENSION IF NOT EXISTS ltree;", provisioning[0].sql.trim())
        assertTrue(commands.filter { !it.provisioning }.none { it.sql.contains("EXTENSION") })

        val all = commands.joinToString("") { it.sql }
        assertTrue(all.indexOf("provisioning.things") < all.indexOf("EXTENSION"))
        assertTrue(all.indexOf("EXTENSION") < all.indexOf("provisioning.others"))
    }

    @Test
    fun ensure_database_exists_creates_a_database_under_a_one_second_command_timeout() {
        val name = newDatabaseName()
        PostgresqlMigrator().ensureDatabaseExists(M6.url(name), Db.props())
        assertTrue(M6.databaseExists(name))
    }

    private fun installExtension(migrator: Migrator, databaseName: String) {
        M6.dataSource(databaseName).use { ds ->
            ds.connection.use { conn ->
                val migration = SchemaMigration.determine(conn, Extension("ltree"))
                assertEquals(SchemaPatchDifference.CREATE, migration.difference)
                migrator.applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE)
            }
        }
    }

    /** DROP DATABASE waits for a transaction that updated the database's pg_database row. */
    private fun whileTheDatabaseRowIsLocked(databaseName: String, action: () -> Unit): Duration =
        whileBlocked(Db.database, SqlText().append("ALTER DATABASE ").appendIdentifier(Identifier.of(databaseName)).append(" CONNECTION LIMIT 50").toString(), action)

    /** A second CREATE EXTENSION waits on pg_extension's unique name index for the first one's transaction. */
    private fun whileTheExtensionIsBeingInstalledElsewhere(databaseName: String, action: () -> Unit): Duration =
        whileBlocked(databaseName, "CREATE EXTENSION ltree", action)

    private fun whileBlocked(database: String, blockingStatement: String, action: () -> Unit): Duration {
        M6.dataSource(database, maxPool = 1).use { ds ->
            ds.connection.use { blocker ->
                blocker.autoCommit = false
                M6.exec(blocker, blockingStatement)
                val started = System.nanoTime()
                val released = CompletableFuture.runAsync { Thread.sleep(3_000); blocker.rollback() }
                try {
                    action()
                } finally {
                    released.get(10, TimeUnit.SECONDS)
                }
                return Duration.ofNanos(System.nanoTime() - started)
            }
        }
    }
}
