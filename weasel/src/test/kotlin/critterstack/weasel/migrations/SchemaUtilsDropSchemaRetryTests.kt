package critterstack.weasel.migrations

import critterstack.weasel.schema.SchemaUtils
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Weasel.Postgresql.Tests `SchemaUtilsDropSchemaRetryTests`. */
class SchemaUtilsDropSchemaRetryTests {
    @Test
    fun succeeds_on_the_first_attempt_without_retrying() {
        var attempts = 0
        SchemaUtils.dropSchema("jdbc:postgresql://nowhere/db", "foo") { _, _ -> attempts++; true }
        assertEquals(1, attempts)
    }

    @Test
    fun retries_until_an_attempt_succeeds() {
        var attempts = 0
        SchemaUtils.dropSchema("jdbc:postgresql://nowhere/db", "foo") { _, _ -> attempts++; attempts == 3 }
        assertEquals(3, attempts)
    }

    @Test
    fun throws_when_every_attempt_fails() {
        var attempts = 0
        val ex = assertThrows<IllegalStateException> {
            SchemaUtils.dropSchema("jdbc:postgresql://nowhere/db", "foo") { _, _ -> attempts++; false }
        }
        assertEquals("Unable to drop schema: foo", ex.message)
        assertEquals(3, attempts)
    }

    @Test
    fun passes_the_connection_string_and_schema_name_to_each_attempt() {
        val calls = ArrayList<Pair<String, String>>()
        assertThrows<IllegalStateException> {
            SchemaUtils.dropSchema("jdbc:postgresql://localhost/weasel_testing", "some_schema") { cs, schema -> calls += cs to schema; false }
        }
        assertTrue(calls.all { it.first == "jdbc:postgresql://localhost/weasel_testing" })
        assertTrue(calls.all { it.second == "some_schema" })
    }

    @Test
    fun does_not_swallow_an_exception_thrown_by_an_attempt() {
        var attempts = 0
        val ex = assertThrows<ArithmeticException> {
            SchemaUtils.dropSchema("jdbc:postgresql://nowhere/db", "foo") { _, _ -> attempts++; throw ArithmeticException("boom") }
        }
        assertEquals("boom", ex.message)
        assertEquals(1, attempts)
    }
}
