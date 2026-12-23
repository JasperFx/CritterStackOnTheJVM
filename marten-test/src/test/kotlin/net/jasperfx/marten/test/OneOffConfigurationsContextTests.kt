package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentStore
import net.jasperfx.marten.testing.DocumentTesting
import net.jasperfx.weasel.schema.AutoCreate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import java.util.UUID

/** Marten.Testing's `OneOffConfigurationsContext`: stores built from the test's own settings, in the class's own schema. */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class OneOffConfigurationsContextTests : OneOffConfigurationsContext() {
    @Test
    @Order(1)
    fun the_schema_is_named_for_the_test_class() {
        assertEquals("oneoffconfigurationscontexttests", schemaName)
        assertEquals(schemaName, store.options.databaseSchemaName, "with no settings given, the store has every default but its schema")
        assertEquals(AutoCreate.ALL, store.options.autoCreate)
    }

    @Test
    @Order(2)
    fun the_store_is_built_from_the_tests_own_settings_on_an_empty_schema() {
        val built = storeOptions { it.document(Ledger::class.java) { m -> m.useNumericRevisions(true).alias("books") } }
        assertSame(built, store)
        assertFalse(Rows.exists(schemaName, "mt_doc_books"), "nothing is created until the type is used")

        val ledger = Ledger(owner = "ada", balance = 3)
        DocumentTesting.store(session, ledger)
        session.saveChanges()
        assertEquals(1L, Rows.count(schemaName, "mt_doc_books"))
        staleSession = session
        staleStore = built
    }

    @Test
    @Order(3)
    fun building_the_store_again_drops_the_schema_first_unless_told_to_keep_it() {
        storeOptions { it.registerDocumentType(Ledger::class.java) }
        assertFalse(Rows.exists(schemaName, "mt_doc_books"), "the last test's table went with the schema")

        DocumentTesting.store(session, Ledger(keptId, "bob", 1))
        session.saveChanges()
        val first = session

        val second = storeOptions(false) { it.registerDocumentType(Ledger::class.java) }
        assertNotSame(first, session, "a new store means a new session")
        assertEquals(Ledger(keptId, "bob", 1), second.querySession().use { it.load(Ledger::class.java, keptId) }, "cleanAll = false keeps the schema")
    }

    @Test
    @Order(4)
    fun what_a_test_opened_is_closed_after_it() {
        assertThrows(IllegalStateException::class.java) { staleSession!!.load(Ledger::class.java, keptId) }
        assertNotSame(staleStore, store, "and the next test builds its own store")
    }

    @Test
    @Order(5)
    fun a_separate_store_works_in_the_same_schema() {
        storeOptions { it.registerDocumentType(Ledger::class.java) }
        DocumentTesting.store(session, Ledger(keptId, "cy", 9))
        session.saveChanges()

        val other = separateStore { it.registerDocumentType(Ledger::class.java) }
        assertNotSame(store, other)
        assertEquals(schemaName, other.options.databaseSchemaName)
        assertNotNull(other.querySession().use { it.load(Ledger::class.java, keptId) }, "it reads what the test's store wrote")
    }

    @Test
    @Order(6)
    fun the_sql_of_the_tests_stores_is_recorded_with_its_schema_changes_apart() {
        storeOptions { it.registerDocumentType(Ledger::class.java) }
        session.load(Ledger::class.java, keptId)
        assertEquals(1, sql.statements().size, sql.executedSql())
        assertTrue(sql.schemaChanges().any { it.contains("mt_doc_ledger", ignoreCase = true) }, "the table's DDL is a schema change, not a composite")
    }

    @Test
    fun a_context_may_name_its_schema_and_never_public() {
        class Named : OneOffConfigurationsContext("named_schema")
        assertEquals("named_schema", Named().schemaName)
        class Public : OneOffConfigurationsContext("public")
        assertThrows(IllegalArgumentException::class.java) { Public() }
    }

    companion object {
        private val keptId = UUID.randomUUID()
        private var staleSession: DocumentSession? = null
        private var staleStore: DocumentStore? = null
    }
}
