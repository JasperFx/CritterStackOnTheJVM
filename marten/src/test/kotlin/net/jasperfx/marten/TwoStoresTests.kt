package net.jasperfx.marten

import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.schema.AutoCreate
import net.jasperfx.weasel.schema.SchemaPatchDifference
import net.jasperfx.weasel.testing.Db
import net.jasperfx.weasel.testing.Results
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Several stores in one JVM (#32): two stores side by side over two schemas of one database, and over two databases.
 * A store keeps nothing in a global or a static, so neither sees the other's settings, schema record or data, and two
 * named stores do not wait on each other's migration lock.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TwoStoresTests {
    private val dataSource = TestDataSource()
    private val secondDatabase = Db.database + "_second_store"

    @BeforeAll
    fun createTheSecondDatabase() {
        dataSource.connection.use { conn ->
            val exists = conn.prepareStatement("select count(*) from pg_database where datname = ?").use { ps ->
                ps.setString(1, secondDatabase)
                ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) > 0 }
            }
            if (!exists) {
                // CREATE DATABASE takes no parameters: the name goes through Identifier, quoted like quote_ident
                conn.createStatement().use { it.execute("create database " + Identifier.of(secondDatabase).sql) } // sql-gate: an Identifier's quoted form
            }
        }
    }

    @AfterAll
    fun dropTheSecondDatabase() {
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute("drop database if exists " + Identifier.of(secondDatabase).sql + " with (force)") } // sql-gate: an Identifier's quoted form
        }
    }

    private class Recording(val store: String?) : StoreObserver {
        override fun forStore(storeName: String): StoreObserver = Recording(storeName)
    }

    @Test
    fun two_stores_over_two_schemas_of_one_database() {
        TestSchemas.drop(dataSource, "two_stores_orders")
        TestSchemas.drop(dataSource, "two_stores_billing")
        val observer = Recording(null)

        // Different in every way a store can differ: identity, tenancy, metadata, AutoCreate
        val orders = StoreOptions.builder(dataSource).storeName("orders").databaseSchemaName("two_stores_orders").observer(observer).buildStore()
        val billing = StoreOptions.builder(dataSource).storeName("billing").databaseSchemaName("two_stores_billing").observer(observer)
            .autoCreate(AutoCreate.CREATE_ONLY)
            .events { it.streamIdentity(StreamIdentity.AS_STRING).tenancyStyle(TenancyStyle.CONJOINED).enableAllMetadata() }
            .buildStore()

        assertEquals("orders", (orders.options.observer as Recording).store, "each store's observer callbacks carry its own name")
        assertEquals("billing", (billing.options.observer as Recording).store)
        assertNotEquals(orders.options.applyChangesLockId, billing.options.applyChangesLockId, "sharing a database, the two take different advisory locks")

        // applied at the same time: neither waits for the other's lock, and neither touches the other's schema
        val applying = listOf(orders, billing).map { store -> CompletableFuture.supplyAsync { store.storage.applyAllConfiguredChangesToDatabase() } }
        for (apply in applying) assertEquals(SchemaPatchDifference.CREATE, apply.get(60, TimeUnit.SECONDS))
        orders.storage.assertDatabaseMatchesConfiguration()
        billing.storage.assertDatabaseMatchesConfiguration()

        assertEquals(listOf("two_stores_orders"), orders.storage.allSchemaNames())
        assertEquals(listOf("two_stores_billing"), billing.storage.allSchemaNames())
        assertEquals("uuid", columnType("two_stores_orders", "mt_streams", "id"))
        assertEquals("character varying", columnType("two_stores_billing", "mt_streams", "id"))

        StoreTesting.appendEvents(orders.options, UUID.randomUUID(), 3)
        StoreTesting.appendEvents(billing.options, "invoice-1", 2, "acme")
        StoreTesting.appendEvents(billing.options, "invoice-2", 2, "acme")
        assertEquals(3, orders.advanced.fetchEventStoreStatistics().eventCount)
        assertEquals(1, orders.advanced.fetchEventStoreStatistics().streamCount)
        assertEquals(4, billing.advanced.fetchEventStoreStatistics().eventCount)
        assertEquals(2, billing.advanced.fetchEventStoreStatistics().streamCount)

        orders.advanced.clean.deleteAllEventData()
        assertEquals(0, orders.advanced.fetchEventStoreStatistics().eventCount)
        assertEquals(4, billing.advanced.fetchEventStoreStatistics().eventCount, "cleaning one store leaves the other's events")

        orders.advanced.clean.completelyRemoveAll()
        assertEquals(emptyList<String>(), StoreTesting.martenObjects(dataSource, "two_stores_orders"))
        billing.storage.assertDatabaseMatchesConfiguration()
        assertEquals(4, billing.advanced.fetchEventStoreStatistics().eventCount, "removing one store's objects leaves the other's")
        Results.line("store-schema", "- two stores (`orders`: Guid streams, single tenancy; `billing`: string streams, conjoined, all metadata) over two schemas of one database: applied concurrently, each matches its own configuration, and cleaning or removing one leaves the other.")
    }

    @Test
    fun two_stores_over_two_databases() {
        val second = TestDataSource(database = secondDatabase)
        TestSchemas.drop(dataSource, "two_stores_shared_name")
        TestSchemas.drop(second, "two_stores_shared_name")

        // The same schema name in both, and both with the default name: only the data source tells them apart
        val here = StoreOptions.builder(dataSource).databaseSchemaName("two_stores_shared_name").buildStore()
        val there = StoreOptions.builder(second).databaseSchemaName("two_stores_shared_name")
            .events { it.streamIdentity(StreamIdentity.AS_STRING) }.buildStore()

        here.storage.applyAllConfiguredChangesToDatabase()
        assertFalse(StoreTesting.relationExists(second, "two_stores_shared_name", "mt_events"), "applying one store creates nothing in the other's database")
        there.storage.applyAllConfiguredChangesToDatabase()
        here.storage.assertDatabaseMatchesConfiguration()
        there.storage.assertDatabaseMatchesConfiguration()

        StoreTesting.appendEvents(here.options, UUID.randomUUID(), 2)
        StoreTesting.appendEvents(there.options, "a-key", 5)
        assertEquals(2, here.advanced.fetchEventStoreStatistics().eventCount)
        assertEquals(5, there.advanced.fetchEventStoreStatistics().eventCount)

        there.advanced.clean.completelyRemoveAll()
        assertEquals(2, here.advanced.fetchEventStoreStatistics().eventCount)
        here.storage.assertDatabaseMatchesConfiguration()
        Results.line("store-schema", "- two stores over two databases (the same schema name in both): each applies, asserts and counts its own.")
    }

    @Test
    fun a_store_remembers_only_its_own_schema_checks() {
        TestSchemas.drop(dataSource, "two_stores_checks")
        val first = StoreOptions.builder(dataSource).databaseSchemaName("two_stores_checks").buildStore()
        first.storage.ensureEventStorageExists()
        TestSchemas.drop(dataSource, "two_stores_checks")

        // A second store of the same settings has checked nothing yet, so it creates the schema again
        val second = StoreOptions.builder(dataSource).databaseSchemaName("two_stores_checks").buildStore()
        second.storage.ensureEventStorageExists()
        assertTrue(StoreTesting.relationExists(dataSource, "two_stores_checks", "mt_events"))
    }

    private fun columnType(schema: String, table: String, column: String): String = dataSource.connection.use { conn ->
        conn.prepareStatement("select data_type from information_schema.columns where table_schema = ? and table_name = ? and column_name = ?").use { ps ->
            ps.setString(1, schema); ps.setString(2, table); ps.setString(3, column)
            ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
        }
    }
}
