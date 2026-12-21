package critterstack.weasel.migrations

import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException

/** Weasel.Postgresql.Tests `insufficient_privilege_detection` (weasel#598). */
class insufficient_privilege_detection {
    private fun errorWith(sqlState: String) = SQLException("permission denied", sqlState)

    @Test
    fun recognises_42501() = assertTrue(PostgresqlMigrator().isInsufficientPrivilege(errorWith("42501")))

    @Test
    fun does_not_claim_an_undefined_table_or_a_syntax_error() {
        val migrator = PostgresqlMigrator()
        assertFalse(migrator.isInsufficientPrivilege(errorWith("42P01")))
        assertFalse(migrator.isInsufficientPrivilege(errorWith("42601")))
        assertFalse(migrator.isInsufficientPrivilege(RuntimeException("boom")))
    }

    @Test
    fun names_the_role_from_the_connection() {
        Db.connect().use { assertEquals("postgres", PostgresqlMigrator().roleFor(it)) }
    }
}
