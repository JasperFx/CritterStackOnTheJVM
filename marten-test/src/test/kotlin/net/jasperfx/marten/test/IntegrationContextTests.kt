package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentTracking
import net.jasperfx.marten.testing.DocumentTesting
import net.jasperfx.marten.testing.StoreTesting
import net.jasperfx.marten.testing.TestDataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.util.UUID

/** Marten.Testing's `IntegrationContext`: the default shared store, and a one-off store for one test. */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class IntegrationContextTests : IntegrationContext() {
    @Test
    @Order(1)
    fun the_store_is_the_default_shared_one() {
        assertSame(fixture.store, store)
        assertEquals(DefaultStoreFixture.SCHEMA, store.options.databaseSchemaName)
    }

    @Test
    @Order(2)
    fun a_test_may_replace_the_store_with_one_of_its_own_settings() {
        val schema = storeOptions { it.document(Ledger::class.java) { m -> m.useNumericRevisions(true) } }
        assertEquals("integrationcontexttests", schema)
        assertNotSame(fixture.store, store)
        assertTrue(store.mappingFor(Ledger::class.java).useNumericRevisions)

        DocumentTesting.store(session, Ledger(id, "ada", 1))
        session.saveChanges()
        assertNotNull(session.load(Ledger::class.java, id))
    }

    @Test
    @Order(3)
    fun the_next_test_is_back_on_the_shared_store() {
        assertSame(fixture.store, store)
    }

    @Test
    fun a_session_of_each_kind_can_be_opened_for_the_test() {
        DocumentTesting.store(session, Undeclared(id, "kept"))
        session.saveChanges()

        val identity = openSession(DocumentTracking.IDENTITY_ONLY)
        assertSame(identity.load(Undeclared::class.java, id), identity.load(Undeclared::class.java, id))
        val lightweight = openSession(DocumentTracking.NONE)
        assertNotSame(lightweight.load(Undeclared::class.java, id), lightweight.load(Undeclared::class.java, id))
    }

    @Test
    fun a_separate_store_shares_the_schema_of_the_shared_one() {
        val other = separateStore()
        assertNotSame(store, other)
        assertEquals(DefaultStoreFixture.SCHEMA, other.options.databaseSchemaName)
    }

    companion object {
        private val id = UUID.randomUUID()
    }
}

/** Marten.Testing's `DestructiveIntegrationContext`: the shared schema is removed before and after each test. */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class DestructiveIntegrationContextTests : DestructiveIntegrationContext() {
    private fun objects() = StoreTesting.martenObjects(TestDataSource(), DefaultStoreFixture.SCHEMA)

    @Test
    @Order(1)
    fun the_test_starts_on_a_schema_with_nothing_of_martens_in_it() {
        assertEquals(emptyList<String>(), objects())
        DocumentTesting.store(session, Undeclared(name = "made a table"))
        session.saveChanges()
        assertTrue(objects().contains("mt_doc_undeclared"))
    }

    @Test
    @Order(2)
    fun and_so_does_the_next_one() {
        assertEquals(emptyList<String>(), objects(), "what the last test made was removed after it and before this one")
        // the shared store creates what it needs again
        DocumentTesting.store(session, Undeclared(name = "made again"))
        session.saveChanges()
        assertEquals(1L, Rows.count(DefaultStoreFixture.SCHEMA, "mt_doc_undeclared"))
    }
}

/** The annotation form of the destructive context. */
@MartenTest(destructive = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class DestructiveMartenTestTests {
    @Test
    @Order(1)
    fun the_schema_is_empty_before_a_test(session: net.jasperfx.marten.DocumentSession) {
        assertEquals(emptyList<String>(), StoreTesting.martenObjects(TestDataSource(), DefaultStoreFixture.SCHEMA))
        DocumentTesting.store(session, Undeclared(name = "made a table"))
        session.saveChanges()
    }

    @Test
    @Order(2)
    fun and_before_the_next() {
        assertEquals(emptyList<String>(), StoreTesting.martenObjects(TestDataSource(), DefaultStoreFixture.SCHEMA))
    }
}
