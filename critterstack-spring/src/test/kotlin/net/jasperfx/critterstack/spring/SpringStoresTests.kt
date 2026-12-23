package net.jasperfx.critterstack.spring

import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.test.TestDatabase
import net.jasperfx.marten.test.TestSchemas
import net.jasperfx.marten.testing.DocumentTesting
import net.jasperfx.marten.testing.StoreTesting
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.NoSuchBeanDefinitionException
import org.springframework.beans.factory.NoUniqueBeanDefinitionException
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.util.UUID

internal data class SpringNote(val id: UUID = UUID.randomUUID(), var text: String = "")

@Configuration
open class OneStoreConfiguration {
    @Bean open fun store(): DocumentStore =
        StoreOptions.builder(TestDatabase.current().dataSource()).databaseSchemaName("spring_stores_orders").buildStore()
}

@Configuration
open class TwoStoresConfiguration {
    @Bean open fun orders(): DocumentStore =
        StoreOptions.builder(TestDatabase.current().dataSource()).databaseSchemaName("spring_stores_orders").buildStore()

    @Bean open fun billing(): DocumentStore =
        StoreOptions.builder(TestDatabase.current().dataSource()).databaseSchemaName("spring_stores_billing").storeName("billing").buildStore()
}

/**
 * The store of a Spring application for its tests (#35): Marten's `HostExtensions.DocumentStore()` and
 * `CleanAllMartenDataAsync()`, on a plain Spring Framework context (no Boot).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SpringStoresTests {
    private val database = TestDatabase.current().dataSource()
    private val one = AnnotationConfigApplicationContext(OneStoreConfiguration::class.java)
    private val two = AnnotationConfigApplicationContext(TwoStoresConfiguration::class.java)

    @BeforeAll
    fun emptySchemas() {
        TestSchemas.drop(database, "spring_stores_orders")
        TestSchemas.drop(database, "spring_stores_billing")
    }

    @AfterAll
    fun close() {
        one.close()
        two.close()
    }

    private fun write(store: DocumentStore, events: Int) {
        store.lightweightSession().use { session ->
            DocumentTesting.store(session, SpringNote(text = "a"))
            DocumentTesting.store(session, SpringNote(text = "b"))
            session.saveChanges()
        }
        store.storage.ensureEventStorageExists()
        StoreTesting.appendEvents(store.options, UUID.randomUUID(), events)
    }

    private fun count(sql: String) = StoreTesting.scalarLong(database, sql)

    @Test
    fun the_store_is_found_in_the_application_context() {
        assertSame(one.getBean(DocumentStore::class.java), SpringStores.documentStore(one))
        assertSame(SpringStores.documentStore(one), one.documentStore(), "the Kotlin extension is the same call")
    }

    @Test
    fun a_store_is_found_by_its_bean_name_when_the_application_has_several() {
        assertEquals("spring_stores_billing", SpringStores.documentStore(two, "billing").options.databaseSchemaName)
        assertNotSame(two.documentStore("orders"), two.documentStore("billing"))
        assertThrows(NoUniqueBeanDefinitionException::class.java) { SpringStores.documentStore(two) }
        assertThrows(NoSuchBeanDefinitionException::class.java) { SpringStores.documentStore(two, "shipping") }
    }

    @Test
    fun clean_all_deletes_every_document_and_event_and_keeps_the_tables() {
        val store = one.documentStore()
        write(store, 3)
        assertEquals(2L, count("select count(*) from spring_stores_orders.mt_doc_springnote"))
        assertEquals(3L, count("select count(*) from spring_stores_orders.mt_events"))

        SpringStores.cleanAllMartenData(one)

        assertEquals(0L, count("select count(*) from spring_stores_orders.mt_doc_springnote"))
        assertEquals(0L, count("select count(*) from spring_stores_orders.mt_events"))
        assertEquals(0L, count("select count(*) from spring_stores_orders.mt_streams"))
        assertTrue(StoreTesting.relationExists(database, "spring_stores_orders", "mt_doc_springnote"), "the tables stay")

        write(store, 1)
        assertEquals(1L, count("select max(seq_id) from spring_stores_orders.mt_events"), "and the event sequence starts again")
        one.cleanAllMartenData()
        assertEquals(0L, count("select count(*) from spring_stores_orders.mt_doc_springnote"))
    }

    @Test
    fun clean_all_of_a_named_store_leaves_the_other_store_alone() {
        write(two.documentStore("orders"), 1)
        write(two.documentStore("billing"), 1)

        SpringStores.cleanAllMartenData(two, "billing")

        assertEquals(0L, count("select count(*) from spring_stores_billing.mt_doc_springnote"))
        assertEquals(0L, count("select count(*) from spring_stores_billing.mt_events"))
        assertTrue(count("select count(*) from spring_stores_orders.mt_doc_springnote") >= 2L, "the other store's documents are still there")
        two.cleanAllMartenData("orders")
        assertEquals(0L, count("select count(*) from spring_stores_orders.mt_doc_springnote"))
    }
}
