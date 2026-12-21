package critterstack.weasel

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Port of Weasel.Postgresql.Tests `PostgresqlObjectNameTests`. Weasel's `PostgresqlObjectName` is [DbObjectName] in
 * the port: its quoted form is [DbObjectName.sql], and [DbObjectName.qualifiedName] is the raw `schema.name`.
 */
class PostgresqlObjectNameTests {
    @Test
    fun ShouldBeCreatedFromDBObjectName_RespectingCaseSensitivityOptions() {
        val name = DbObjectName("sChEmA", "NaMe")

        assertEquals("sChEmA", name.schema.value)
        assertEquals("NaMe", name.name.value)
        // mixed-case identifiers are always quoted to preserve case
        assertEquals("\"sChEmA\".\"NaMe\"", name.sql)
        assertEquals("sChEmA.NaMe", name.qualifiedName)
    }

    /**
     * Weasel compares qualified names case-insensitively, so `sChEmA.NaMe` equals `schema.name`. In PostgreSQL those
     * are two different objects once quoted, and the port compares exactly; equal names are equal with equal hashes.
     */
    @Test
    fun ShouldEqualsDbObjectName_IfQualifiedNameMatches() {
        val one = DbObjectName("sChEmA", "NaMe")
        val other = DbObjectName.parse("sChEmA.NaMe")

        assertEquals(one, other)
        assertEquals(other, one)
        assertEquals(one.hashCode(), other.hashCode())
        assertNotEquals(one, DbObjectName("schema", "name"))
    }
}
