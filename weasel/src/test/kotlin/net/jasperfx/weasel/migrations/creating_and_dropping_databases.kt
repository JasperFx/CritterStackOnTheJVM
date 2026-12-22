package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.connections.DataSourceFactory
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import javax.sql.DataSource

/** The collection the database tests use: Weasel's nested `Databases` classes. */
class TestDatabases(factory: DataSourceFactory, masterUrl: String = M6.url()) : SingleServerDatabaseCollection<TestDatabaseWithTables>(factory, masterUrl) {
    override fun buildDatabase(databaseName: String, dataSource: DataSource) = TestDatabaseWithTables(databaseName, dataSource)
}

/** Weasel.Postgresql.Tests `Migrations/creating_and_dropping_databases.cs` (class `SingleInstanceDatabaseCollectionTests`). */
class SingleInstanceDatabaseCollectionTests {
    private val factory = M6.factory()
    private val theDatabases = TestDatabases(factory).apply { dropAndRecreate = true }
    private val names = List(3) { M6.newDatabaseName("collection") }

    @AfterEach
    fun tearDown() {
        factory.close()
        for (name in names) M6.dropDatabase(name)
    }

    @Test
    fun can_build_databases_once() {
        val one = theDatabases.findOrCreateDatabase(names[0])
        val two = theDatabases.findOrCreateDatabase(names[1])
        val three = theDatabases.findOrCreateDatabase(names[2])
        assertNotSame(one, two)
        assertNotSame(two, three)
        assertSame(one, theDatabases.findOrCreateDatabase(names[0]))
        assertSame(two, theDatabases.findOrCreateDatabase(names[1]))
        assertSame(three, theDatabases.findOrCreateDatabase(names[2]))
    }

    @Test
    fun drop_and_recreate_leaves_the_database_in_place() {
        Db.connect().use { DatabaseSpecification().buildDatabase(it, names[0]) }
        theDatabases.findOrCreateDatabase(names[0])
        assertTrue(M6.databaseExists(names[0]))

        M6.factory().use { other ->
            TestDatabases(other).apply { dropAndRecreate = true }.findOrCreateDatabase(names[0])
        }
        assertTrue(M6.databaseExists(names[0]))
    }
}

/** Weasel.Postgresql.Tests `Migrations/creating_and_dropping_databases`. */
class creating_and_dropping_databases {
    private var databaseCount = 0

    private fun assertCanCreateDatabase(configure: (DatabaseSpecification) -> Unit = {}) {
        val databaseName = M6.newDatabaseName("database${++databaseCount}")
        val specification = DatabaseSpecification().also(configure)
        try {
            Db.connect().use { conn ->
                assertFalse(databaseName in PostgresqlDatabases.allDatabaseNames(conn))
                specification.buildDatabase(conn, databaseName)
                assertTrue(databaseName in PostgresqlDatabases.allDatabaseNames(conn))
            }
        } finally {
            M6.dropDatabase(databaseName)
        }
    }

    /** Commented out of Weasel's run (`//[Fact]`); kept disabled here too. */
    @Disabled("not a test in Weasel either: its [Fact] is commented out")
    @Test
    fun all_defaults() {
        assertCanCreateDatabase()
        assertCanCreateDatabase { it.encoding = "UTF-8" }
        assertCanCreateDatabase { it.owner = "postgres" }
        assertCanCreateDatabase { it.connectionLimit = 5 }
    }
}
