package critterstack.weasel.migrations

import critterstack.weasel.schema.InsufficientDatabasePrivilegeException
import critterstack.weasel.schema.Migrator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData

/** Weasel.Core.Tests `insufficient_privilege_translation`: a proxied JDBC connection in place of the fake `DbConnection`. */
class insufficient_privilege_translation {
    private class PrivilegeMigrator(private val isPrivilege: Boolean) : Migrator() {
        override fun isInsufficientPrivilege(exception: Throwable): Boolean = isPrivilege
    }

    /** Reports catalog `things` and user `app_writer`, as the fake's connection string did. */
    private fun fakeConnection(): Connection {
        val metaData = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DatabaseMetaData::class.java)) { _, method, _ ->
            when (method.name) { "getUserName" -> "app_writer"; else -> throw UnsupportedOperationException(method.name) }
        } as DatabaseMetaData
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, _ ->
            when (method.name) {
                "getCatalog" -> "things"
                "getMetaData" -> metaData
                else -> throw UnsupportedOperationException(method.name)
            }
        } as Connection
    }

    @Test
    fun a_failure_the_provider_does_not_recognise_comes_back_unchanged() {
        val original = RuntimeException("relation does not exist")
        assertSame(original, PrivilegeMigrator(false).translateMigrationFailure(fakeConnection(), "create table foo ()", original))
    }

    @Test
    fun a_permission_failure_is_named_and_keeps_the_original() {
        val original = RuntimeException("permission denied for schema things")
        val translated = PrivilegeMigrator(true).translateMigrationFailure(fakeConnection(), "create table things.foo ()", original)
        assertTrue(translated is InsufficientDatabasePrivilegeException)
        translated as InsufficientDatabasePrivilegeException
        assertSame(original, translated.cause)
        assertEquals("app_writer", translated.role)
        assertEquals("things", translated.database)
        assertEquals("create table things.foo ()", translated.statement)
    }

    @Test
    fun the_message_names_the_role_the_statement_and_both_remedies() {
        val message = InsufficientDatabasePrivilegeException.toMessage("app_writer", "things", "create table things.foo ()", "permission denied for schema things")
        for (expected in listOf("app_writer", "things", "permission denied for schema things", "create table things.foo ()", "grant the role", "db-patch", "AutoCreate.None")) {
            assertTrue(message.contains(expected), expected)
        }
    }

    @Test
    fun the_message_still_reads_when_there_is_no_role_to_name() {
        val message = InsufficientDatabasePrivilegeException.toMessage(null, null, null, "permission denied")
        assertTrue(message.startsWith("The connection's role does not have permission"))
        assertFalse(message.contains("Statement:"))
    }
}
