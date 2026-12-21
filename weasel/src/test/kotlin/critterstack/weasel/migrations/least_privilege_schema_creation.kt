package critterstack.weasel.migrations

import critterstack.weasel.DbObjectName
import critterstack.weasel.Identifier
import critterstack.weasel.SqlText
import critterstack.weasel.schema.AutoCreate
import critterstack.weasel.schema.InsufficientDatabasePrivilegeException
import critterstack.weasel.schema.PostgresqlMigrator
import critterstack.weasel.schema.SchemaMigration
import critterstack.weasel.schema.SchemaPatchDifference
import critterstack.weasel.testing.Db
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.DriverManager

/**
 * Weasel.Postgresql.Tests `least_privilege_schema_creation`: a role with USAGE + CREATE on the schema but not CREATE
 * on the database. The role is `m6_least_privilege` (created once, never dropped by Weasel's test either); the quoted
 * schema is `M6MixedCase`. Tables are [TestTable]s until the table delta lands.
 */
class least_privilege_schema_creation {
    private val schemaName = "m6_least_privilege"

    private fun sql(): SqlText = SqlText()

    @Test
    fun schema_creation_is_guarded_by_an_existence_check() {
        val sql = sql().also { PostgresqlMigrator().writeSchemaCreationSql(listOf("one"), it) }.toString()
        assertTrue(sql.contains("IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = 'one')"))
        assertTrue(sql.contains("WHEN duplicate_schema THEN NULL;"))
        assertTrue(sql.contains("WHEN unique_violation THEN NULL;"))
    }

    @Test
    fun schema_name_is_escaped_into_the_existence_check() {
        val sql = sql().also { PostgresqlMigrator().writeSchemaCreationSql(listOf("it's"), it) }.toString()
        assertTrue(sql.contains("nspname = 'it''s'"))
    }

    @Test
    fun a_quoted_schema_name_is_checked_by_the_name_the_catalog_holds() {
        val sql = sql().also { PostgresqlMigrator().writeSchemaCreationSql(listOf("\"MixedCase\""), it) }.toString()
        assertTrue(sql.contains("nspname = 'MixedCase'"))
        assertFalse(sql.contains("nspname = '\"MixedCase\"'"))
        assertTrue(sql.contains("CREATE SCHEMA IF NOT EXISTS \"MixedCase\""))
    }

    @Test
    fun undoubling_and_literal_escaping_compose() {
        val sql = sql().also { PostgresqlMigrator().writeSchemaCreationSql(listOf("\"it\"\"s\""), it) }.toString()
        assertTrue(sql.contains("nspname = 'it\"s'"))
    }

    @Test
    fun a_quoted_schema_name_does_not_reintroduce_the_permission_failure() {
        ensureRole()
        Db.connect().use { conn ->
            M6.exec(conn, sql().append("CREATE SCHEMA IF NOT EXISTS ").appendIdentifier(Identifier.of(QUOTED_SCHEMA)).append("; GRANT USAGE, CREATE ON SCHEMA ")
                .appendIdentifier(Identifier.of(QUOTED_SCHEMA)).append(" TO ").appendIdentifier(Identifier.of(ROLE_NAME)).toString())
        }
        val script = sql().also { PostgresqlMigrator().writeSchemaCreationSql(listOf("\"$QUOTED_SCHEMA\""), it) }.toString()
        leastPrivilegeConnection().use { M6.exec(it, script) }
    }

    @Test
    fun can_apply_a_delta_to_an_existing_schema_without_create_on_the_database() {
        grantSchema()
        val table = TestTable(schemaName, "documents").addColumn("id", "int4")
        leastPrivilegeConnection().use { conn ->
            val migration = SchemaMigration.determine(conn, table)
            assertEquals(SchemaPatchDifference.CREATE, migration.difference)
            PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE)
            assertEquals(SchemaPatchDifference.NONE, SchemaMigration.determine(conn, table).difference)
        }
    }

    @Test
    fun still_fails_when_the_schema_is_missing_and_the_role_cannot_create_one() {
        grantSchema()
        val table = TestTable("m6_least_privilege_absent", "documents").addColumn("id", "int4")
        leastPrivilegeConnection().use { conn ->
            val migration = SchemaMigration.determine(conn, table)
            val exception = assertThrows<InsufficientDatabasePrivilegeException> {
                PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE)
            }
            assertEquals("42501", (exception.cause as PSQLException).sqlState)
            assertEquals(ROLE_NAME, exception.role)
            assertTrue(exception.message!!.contains(ROLE_NAME))
            assertTrue(exception.statement!!.contains("CREATE SCHEMA"))
            assertTrue(exception.message!!.contains("AutoCreate.None"))
        }
    }

    @Test
    fun a_refused_alter_on_someone_elses_table_is_named_too() {
        grantSchema()
        val owned = DbObjectName(schemaName, "owned_elsewhere")
        Db.connect().use { conn ->
            M6.exec(conn, sql().append("create table ").appendIdentifier(owned).append(" (id int4 primary key); grant select on ")
                .appendIdentifier(owned).append(" to ").appendIdentifier(Identifier.of(ROLE_NAME)).toString())
        }
        val table = TestTable(owned).addColumn("id", "int4").addColumn("name")
        leastPrivilegeConnection().use { conn ->
            val migration = SchemaMigration.determine(conn, table)
            assertEquals(SchemaPatchDifference.UPDATE, migration.difference)
            val exception = assertThrows<InsufficientDatabasePrivilegeException> {
                PostgresqlMigrator().applyAll(conn, migration, AutoCreate.CREATE_OR_UPDATE)
            }
            assertEquals("42501", (exception.cause as PSQLException).sqlState)
            assertTrue(exception.statement!!.contains("owned_elsewhere"))
        }
    }

    private fun leastPrivilegeConnection(): Connection =
        DriverManager.getConnection(M6.url(), Db.props(mapOf("user" to ROLE_NAME, "password" to ROLE_NAME)))

    private fun grantSchema() {
        ensureRole()
        M6.resetSchema(schemaName)
        M6.dropSchema("m6_least_privilege_absent")
        Db.connect().use { conn ->
            M6.exec(conn, sql().append("GRANT USAGE, CREATE ON SCHEMA ").appendIdentifier(Identifier.of(schemaName))
                .append(" TO ").appendIdentifier(Identifier.of(ROLE_NAME)).toString())
        }
    }

    companion object {
        const val ROLE_NAME = "m6_least_privilege"
        const val QUOTED_SCHEMA = "M6MixedCase"

        fun ensureRole() = Db.connect().use { conn ->
            val exists = conn.prepareStatement("SELECT 1 FROM pg_roles WHERE rolname = ?").use { ps ->
                ps.setString(1, ROLE_NAME); ps.executeQuery().use { it.next() }
            }
            if (!exists) {
                runCatching {
                    M6.exec(conn, SqlText().append("CREATE ROLE ").appendIdentifier(Identifier.of(ROLE_NAME)).append(" LOGIN PASSWORD ")
                        .appendEscapedLiteral(ROLE_NAME).toString())
                }
            }
        }

        @JvmStatic
        @AfterAll
        fun dropSchemas() {
            for (s in listOf("m6_least_privilege", "m6_least_privilege_absent", QUOTED_SCHEMA)) M6.dropSchema(s)
        }
    }
}
