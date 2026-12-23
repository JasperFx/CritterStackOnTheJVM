package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.QuerySession
import net.jasperfx.marten.testing.DocumentTesting
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.util.UUID

/**
 * #35's "done when": the declared types of a shared store are emptied before each test, and undeclared types are
 * left alone. The annotation form, on the default shared store: Marten.Testing's `IntegrationContext` with
 * `ClearedBeforeEachTest`.
 */
@MartenTest(clearedBeforeEachTest = [Declared::class])
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class MartenTestClearingTests {
    @Test
    @Order(1)
    fun the_first_test_stores_a_document_of_each_type(store: DocumentStore, session: DocumentSession, fixture: DefaultStoreFixture) {
        assertSame(fixture.store, store, "the class runs on the default shared store")
        assertEquals(DefaultStoreFixture.SCHEMA, store.options.databaseSchemaName)

        DocumentTesting.store(session, Declared(declaredId, "emptied before the next test"))
        DocumentTesting.store(session, LeftAlone(undeclaredId, "left alone"))
        session.saveChanges()
        staleSession = session

        assertEquals(1L, Rows.count(DefaultStoreFixture.SCHEMA, "mt_doc_declared"))
        assertEquals(1L, Rows.count(DefaultStoreFixture.SCHEMA, "mt_doc_leftalone"))
    }

    @Test
    @Order(2)
    fun the_declared_type_was_emptied_before_this_test_and_the_undeclared_type_was_left_alone(query: QuerySession) {
        assertEquals(0L, Rows.count(DefaultStoreFixture.SCHEMA, "mt_doc_declared"), "the declared type is emptied before each test")
        assertNull(query.load(Declared::class.java, declaredId))

        assertEquals(1L, Rows.count(DefaultStoreFixture.SCHEMA, "mt_doc_leftalone"), "a type the class did not declare keeps its documents")
        assertNotNull(query.load(LeftAlone::class.java, undeclaredId))
    }

    @Test
    @Order(3)
    fun the_session_a_test_was_handed_is_closed_after_it() {
        val closed = assertThrows(IllegalStateException::class.java) { staleSession!!.load(LeftAlone::class.java, undeclaredId) }
        assertEquals("This session is closed", closed.message)
    }

    @Test
    @Order(4)
    fun a_declared_type_with_no_table_yet_is_mapped_and_emptied_all_the_same(store: DocumentStore) {
        // Declared was never registered on the default store: the first clearing mapped it and created its table
        assertEquals("declared", store.mappingFor(Declared::class.java).alias)
    }

    companion object {
        private val declaredId = UUID.randomUUID()
        private val undeclaredId = UUID.randomUUID()
        private var staleSession: DocumentSession? = null
    }
}
