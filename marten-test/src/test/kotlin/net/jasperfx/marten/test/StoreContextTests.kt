package net.jasperfx.marten.test

import net.jasperfx.marten.DocumentSession
import net.jasperfx.marten.DocumentTracking
import net.jasperfx.marten.testing.DocumentTesting
import org.junit.jupiter.api.Assertions.assertEquals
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

/** The base-class form on a fixture of the test's own: Marten.Testing's `StoreContext<T>`. */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class StoreContextTests : StoreContext<LedgerFixture>(LedgerFixture::class.java) {
    override fun clearedBeforeEachTest(): List<Class<*>> = listOf(Declared::class.java)

    @Test
    @Order(1)
    fun the_store_is_the_fixtures_and_the_session_is_opened_once_per_test() {
        assertSame(fixture.store, store)
        assertEquals("marten_test_ledgers", store.options.databaseSchemaName)
        assertSame(session, session, "one session per test")

        DocumentTesting.store(session, Declared(declaredId))
        DocumentTesting.store(session, Ledger(ledgerId, "ada", 5), 0)
        session.saveChanges()
        staleSession = session
        firstFixture = fixture
    }

    @Test
    @Order(2)
    fun declared_types_are_emptied_before_each_test_and_the_rest_is_left_alone() {
        assertEquals(0L, Rows.count("marten_test_ledgers", "mt_doc_declared"))
        assertEquals(Ledger(ledgerId, "ada", 5), session.load(Ledger::class.java, ledgerId), "Ledger is not declared, so it is still there")
    }

    @Test
    @Order(3)
    fun each_test_gets_a_new_session_and_the_last_ones_is_closed() {
        assertNotSame(staleSession, session)
        assertThrows(IllegalStateException::class.java) { staleSession!!.load(Ledger::class.java, ledgerId) }
        assertSame(firstFixture, fixture, "the fixture is the same instance for every test")
    }

    @Test
    @Order(4)
    fun the_tracking_set_before_the_first_use_decides_the_sessions_kind() {
        documentTracking = DocumentTracking.IDENTITY_ONLY
        val first = session.load(Ledger::class.java, ledgerId)
        assertNotNull(first)
        assertSame(first, session.load(Ledger::class.java, ledgerId), "an identity session hands back the same instance")
    }

    @Test
    @Order(5)
    fun the_sql_of_this_test_alone_is_recorded() {
        assertEquals(emptyList<String>(), sql.statements().filter { it.contains("select") }, "cleared before the test")
        session.load(Ledger::class.java, ledgerId)
        assertEquals(1, sql.statements().size)
        assertTrue(sql.statements().single().startsWith("select d.data from"), sql.executedSql())
    }

    @Test
    @Order(6)
    fun a_closed_session_is_replaced_on_the_next_use() {
        val first = session
        closeSession()
        assertNotSame(first, session)
        assertEquals(1, LedgerFixture.constructed.get() - LedgerFixture.closed.get(), "one live fixture serves the run")
    }

    companion object {
        private val declaredId = UUID.randomUUID()
        private val ledgerId = UUID.randomUUID()
        private var staleSession: DocumentSession? = null
        private var firstFixture: LedgerFixture? = null
    }
}

/** A second class on the same fixture: it is handed the instance the first class used. */
class StoreContextSharingTests : StoreContext<LedgerFixture>(LedgerFixture::class.java) {
    @Test
    fun a_second_class_gets_the_same_fixture_and_the_same_store(injected: LedgerFixture) {
        assertSame(fixture, injected, "a parameter of the fixture's type is the shared instance too")
        assertEquals(1, LedgerFixture.constructed.get() - LedgerFixture.closed.get())
        assertSame(fixture.store, store)
    }
}
