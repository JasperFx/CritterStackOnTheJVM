package net.jasperfx.weasel.migrations

import net.jasperfx.weasel.SqlText
import net.jasperfx.weasel.schema.CreationStyle
import net.jasperfx.weasel.schema.PostgresqlMigrator
import net.jasperfx.weasel.schema.SecurityRights
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Weasel.Postgresql.Tests `DdlRulesTester.cs` (class `MigratorTester`). */
class MigratorTester {
    @Test fun is_transactional_is_true_by_default() = assertTrue(PostgresqlMigrator().isTransactional)
    @Test fun role_is_null_by_default() = assertNull(PostgresqlMigrator().role)
    @Test fun table_creation_is_create_if_not_exists_by_default() = assertEquals(CreationStyle.CREATE_IF_NOT_EXISTS, PostgresqlMigrator().tableCreation)
    @Test fun upsert_rights_are_by_invoker_by_default() = assertEquals(SecurityRights.INVOKER, PostgresqlMigrator().upsertRights)

    @Test
    fun write_transactional_script_with_no_role() {
        val writer = SqlText()
        PostgresqlMigrator().writeScript(writer) { _, w -> w.append("Hello.").appendLine() }
        assertFalse(writer.toString().contains("SET ROLE"))
        assertFalse(writer.toString().contains("RESET ROLE;"))
    }

    /** The role is a name, so it is quoted like `quote_ident`: Weasel wrote `SET ROLE OCD_DBA;`. */
    @Test
    fun write_transactional_script_with_a_role() {
        val rules = PostgresqlMigrator()
        rules.role = "OCD_DBA"
        val writer = SqlText()
        rules.writeScript(writer) { _, w -> w.append("Hello.").appendLine() }
        assertTrue(writer.toString().contains("SET ROLE \"OCD_DBA\";"))
        assertTrue(writer.toString().contains("RESET ROLE;"))
    }
}
