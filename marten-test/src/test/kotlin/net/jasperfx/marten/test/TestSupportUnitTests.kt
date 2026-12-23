package net.jasperfx.marten.test

import net.jasperfx.marten.testing.LaneTestDatabase
import net.jasperfx.marten.testing.NoDatabase
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Marten.Testing's `DisposableTracker`. */
class TestResourcesTests {
    private class Item(val log: MutableList<String>, val name: String, val fails: Boolean = false) : AutoCloseable {
        override fun close() {
            log.add(name)
            if (fails) throw IllegalStateException("$name failed to close")
        }
    }

    @Test
    fun everything_is_closed_once_the_last_added_first() {
        val log = ArrayList<String>()
        val resources = TestResources()
        val first = resources.add(Item(log, "first"))
        resources.add(Item(log, "second"))
        resources.add(first)
        assertEquals(2, resources.size, "an item is tracked once")

        resources.closeAll()
        assertEquals(listOf("second", "first"), log)
        resources.closeAll()
        assertEquals(listOf("second", "first"), log, "closing again closes nothing twice")
        assertEquals(0, resources.size)
    }

    @Test
    fun a_null_is_ignored_and_a_removed_item_is_left_to_the_caller() {
        val log = ArrayList<String>()
        val resources = TestResources()
        assertNull(resources.add<Item?>(null))
        val kept = resources.add(Item(log, "kept"))
        assertTrue(resources.remove(kept))
        assertFalse(resources.remove(kept))
        resources.close()
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun a_failure_to_close_does_not_stop_the_rest_and_is_thrown_at_the_end() {
        val log = ArrayList<String>()
        val resources = TestResources()
        resources.add(Item(log, "a"))
        resources.add(Item(log, "b", fails = true))
        resources.add(Item(log, "c", fails = true))

        val thrown = assertThrows(IllegalStateException::class.java) { resources.closeAll() }
        assertEquals(listOf("c", "b", "a"), log, "every item was closed")
        assertEquals("c failed to close", thrown.message)
        assertEquals(listOf("b failed to close"), thrown.suppressed.map { it.message })
    }
}

/** Where the helpers find their database, and the schema rules. */
class TestDatabaseTests {
    @Test
    fun the_repositorys_own_database_is_found_on_the_test_classpath() {
        assertTrue(TestDatabase.current() is LaneTestDatabase, "the service file in marten's test fixtures names it")
        assertSame(TestDatabase.current(), TestDatabase.current())
        TestDatabase.current().dataSource().connection.use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("select current_database()").use { rs ->
                    rs.next()
                    assertEquals(System.getenv("SPIKE_DATABASE") ?: "spike", rs.getString(1), "the lane's database, as the existing tests take it")
                }
            }
        }
    }

    @Test
    fun the_environment_names_a_database_when_nothing_is_provided() {
        assertNull(TestDatabase.fromEnvironment(emptyMap()))
        assertNull(TestDatabase.fromEnvironment(mapOf(TestDatabase.URL_VARIABLE to " ")))
        val named = TestDatabase.fromEnvironment(mapOf(
            TestDatabase.URL_VARIABLE to "jdbc:postgresql://db.invalid:1/none",
            TestDatabase.USER_VARIABLE to "someone",
        ))
        assertTrue(named!!.dataSource() is JdbcUrlDataSource, "nothing connects until a store does")
    }

    @Test
    fun a_data_source_the_test_built_can_be_handed_over() {
        assertSame(NoDatabase, TestDatabase.of(NoDatabase).dataSource())
    }

    @Test
    fun a_url_as_a_container_gives_one_connects_with_the_session_timeout_the_store_asks_for() {
        // the Compose database stands in for a Testcontainers container: the same three values
        val source = TestDatabase.current().dataSource()
        val (url, user) = source.connection.use { it.metaData.url to it.metaData.userName }
        val database = TestDatabase.of(url, user, "postgres")
        database.dataSource().connection.use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("show idle_in_transaction_session_timeout").use { rs ->
                    rs.next()
                    assertEquals("1min", rs.getString(1))
                }
            }
        }
    }
}

class TestSchemasTests {
    private class `Odd name-with$chars`
    private class `9Lives`

    @Test
    fun a_class_gives_a_schema_name_postgresql_takes_unquoted() {
        assertEquals("testschemastests", TestSchemas.forClass(TestSchemasTests::class.java))
        assertEquals("odd_name_with_chars", TestSchemas.forClass(`Odd name-with$chars`::class.java))
        assertEquals("_9lives", TestSchemas.forClass(`9Lives`::class.java))
    }

    @Test
    fun a_long_class_name_is_cut_to_the_limit_of_a_name() {
        class AVeryLongTestClassNameThatGoesOnAndOnWellPastTheSixtyThreeCharactersPostgresqlKeeps
        val schema = TestSchemas.forClass(AVeryLongTestClassNameThatGoesOnAndOnWellPastTheSixtyThreeCharactersPostgresqlKeeps::class.java)
        assertEquals(63, schema.length)
        assertTrue("averylongtestclassnamethatgoesonandonwellpastthesixtythreecharacterspostgresqlkeeps".startsWith(schema))
    }

    @Test
    fun public_and_blank_are_refused() {
        assertThrows(IllegalArgumentException::class.java) { TestSchemas.checked("public") }
        assertThrows(IllegalArgumentException::class.java) { TestSchemas.checked("PUBLIC") }
        assertThrows(IllegalArgumentException::class.java) { TestSchemas.checked(" ") }
        assertThrows(IllegalArgumentException::class.java) { TestSchemas.drop(NoDatabase, "public") }
        assertEquals("orders_tests", TestSchemas.checked("orders_tests"))
    }

    @Test
    fun a_fixture_refuses_the_public_schema() {
        class PublicFixture : StoreFixture("public")
        assertThrows(IllegalArgumentException::class.java) { PublicFixture() }
    }
}
