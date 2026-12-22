package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.tables.Table
import net.jasperfx.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Weasel.Postgresql.Tests `PostgresqlMigratorTests`. The identifier rules are [net.jasperfx.weasel.Identifier]'s
 * (quote like `quote_ident`; refuse only empty, NUL and over-long names), so Weasel's denylist cases are in the ledger.
 */
class PostgresqlMigratorTests {
    @Test
    fun matches_npgsql_connection() {
        Db.connect().use { assertTrue(PostgresqlMigrator().matchesConnection(it)) }
    }

    @Test
    fun create_table_returns_postgresql_table() {
        val identifier = DbObjectName("public", "test_table")
        val table = PostgresqlMigrator().createTable(identifier)
        assertTrue(table is Table)
        assertEquals(identifier, table.identifier)
    }

    @Test
    fun default_name_data_length_is_64() {
        assertEquals(64, PostgresqlMigrator().nameDataLength)
    }

    @Test
    fun assert_identifier_length_happy_path() {
        val migrator = PostgresqlMigrator()
        for (i in 1 until migrator.nameDataLength) migrator.assertValidIdentifier("a".repeat(i))
    }

    /** Weasel throws `PostgresqlIdentifierTooLongException`; here it is the [IllegalArgumentException] of every identifier check. */
    @Test
    fun assert_identifier_length_exceeding_maximum() {
        val migrator = PostgresqlMigrator()
        assertThrows<IllegalArgumentException> { migrator.assertValidIdentifier("a".repeat(migrator.nameDataLength)) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["mt_doc_user", "mt_stream", "mt_doc_user_hilo", "users$1", "_leading_underscore", "MixedCaseName", "naïve_café", "table-with-dashes", "mt_doc_target.p_tenant_one"])
    fun assert_identifier_still_accepts_ordinary_names(name: String) {
        assertDoesNotThrow { PostgresqlMigrator().assertValidIdentifier(name) }
    }

    @Test
    fun can_ensure_database_that_does_not_exist() {
        val databaseName = M6.newDatabaseName("ensure")
        try {
            PostgresqlMigrator().ensureDatabaseExists(M6.url(databaseName), Db.props())
            assertTrue(M6.databaseExists(databaseName))
        } finally {
            M6.dropDatabase(databaseName)
        }
    }

    @Test
    fun ensure_database_is_idempotent() {
        PostgresqlMigrator().ensureDatabaseExists(M6.url(), Db.props())
    }

    @Test
    fun an_over_length_local_identifier_is_allowed_where_an_object_name_is_not() {
        val migrator = PostgresqlMigrator()
        val tooLong = "a".repeat(migrator.nameDataLength + 10)
        assertThrows<IllegalArgumentException> { migrator.assertValidIdentifier(tooLong) }
        assertDoesNotThrow { migrator.assertValidLocalIdentifier(tooLong) }
    }

    @Test
    fun an_ordinary_local_identifier_passes() {
        val migrator = PostgresqlMigrator()
        assertDoesNotThrow { migrator.assertValidLocalIdentifier("unit price") }
        assertDoesNotThrow { migrator.assertValidLocalIdentifier("pkey_mt_doc_thing_id") }
    }
}
