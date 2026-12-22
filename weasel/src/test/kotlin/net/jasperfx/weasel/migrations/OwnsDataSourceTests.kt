package net.jasperfx.weasel.migrations

import com.zaxxer.hikari.HikariDataSource
import net.jasperfx.weasel.connections.DefaultDataSourceFactory
import net.jasperfx.weasel.connections.SingleDataSourceFactory
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.MigrationLogger
import net.jasperfx.weasel.schema.PostgresqlMigrator
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import javax.sql.DataSource

/** Weasel.Postgresql.Tests `Connections/OwnsDataSourceTests`. A closed Hikari pool stands for a disposed data source. */
class OwnsDataSourceTests {
    private class TestDatabase(dataSource: DataSource, ownsDataSource: Boolean = true) :
        PostgresqlDatabase(MigrationLogger.DEFAULT, AutoCreate.ALL, PostgresqlMigrator(), "owns-test", dataSource, ownsDataSource) {
        override fun buildFeatureSchemas(): List<FeatureSchema> = emptyList()
    }

    @Test
    fun default_factory_owns_the_data_sources_it_builds() {
        M6.factory().use { factory -> assertTrue(factory.ownsDataSource(factory.create(M6.url()))) }
    }

    @Test
    fun single_factory_does_not_own_the_wrapped_data_source() {
        M6.dataSource().use { wrapped ->
            val factory = SingleDataSourceFactory({ M6.dataSourceFor(it) }, M6.url(), wrapped)
            assertFalse(factory.ownsDataSource(wrapped))
        }
    }

    @Test
    fun single_factory_owns_child_data_sources_it_builds_itself() {
        M6.dataSource().use { wrapped ->
            SingleDataSourceFactory({ M6.dataSourceFor(it) }, M6.url(), wrapped).use { factory ->
                val child = factory.create(M6.url() + "?ApplicationName=weasel-owns-test")
                assertNotSame(wrapped, child)
                assertTrue(factory.ownsDataSource(child))
            }
        }
    }

    @Test
    fun dispose_does_not_dispose_data_source_when_not_owned() {
        val dataSource = M6.dataSource()
        val database = TestDatabase(dataSource, ownsDataSource = false)
        assertFalse(database.ownsDataSource)
        database.close()
        assertFalse(dataSource.isClosed)
        dataSource.close()
    }

    @Test
    fun dispose_disposes_data_source_when_owned() {
        val dataSource = M6.dataSource()
        val database = TestDatabase(dataSource, ownsDataSource = true)
        assertTrue(database.ownsDataSource)
        database.close()
        assertTrue(dataSource.isClosed)
    }

    @Test
    fun dispose_disposes_data_source_by_default() {
        val dataSource: HikariDataSource = M6.dataSource()
        val database = TestDatabase(dataSource)
        assertTrue(database.ownsDataSource)
        database.close()
        assertTrue(dataSource.isClosed)
    }
}
