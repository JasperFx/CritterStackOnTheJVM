package critterstack.weasel.migrations

import critterstack.weasel.schema.PostgresqlMigrator
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException

/**
 * Weasel.Postgresql.Tests `PostgresqlMigratorConnectionRetryTests` (weasel#356). A `PostgresException` is a
 * [SQLException] with the SQLSTATE; Npgsql's wrapping is a cause, and an `AggregateException` suppressed exceptions.
 */
class PostgresqlMigratorConnectionRetryTests {
    @Test fun too_many_connections_is_transient() = assertTrue(PostgresqlMigrator.isTransientConnectionFailure("53300"))
    @Test fun configuration_limit_exceeded_is_transient() = assertTrue(PostgresqlMigrator.isTransientConnectionFailure("53400"))
    @Test fun cannot_connect_now_is_transient() = assertTrue(PostgresqlMigrator.isTransientConnectionFailure("57P03"))
    @Test fun disk_full_is_not_transient() = assertFalse(PostgresqlMigrator.isTransientConnectionFailure("53100"))
    @Test fun out_of_memory_is_not_transient() = assertFalse(PostgresqlMigrator.isTransientConnectionFailure("53200"))
    @Test fun syntax_error_is_not_transient() = assertFalse(PostgresqlMigrator.isTransientConnectionFailure("42601"))

    @Test
    fun unknown_sqlstate_is_not_transient() {
        assertFalse(PostgresqlMigrator.isTransientConnectionFailure(null as String?))
        assertFalse(PostgresqlMigrator.isTransientConnectionFailure(""))
    }

    @Test
    fun non_postgres_exceptions_are_not_transient() =
        assertFalse(PostgresqlMigrator().isTransientConnectionFailure(IllegalStateException("boom")))

    @Test
    fun a_bare_too_many_connections_is_transient() = assertTrue(PostgresqlMigrator().isTransientConnectionFailure(tooManyConnections()))

    @Test
    fun a_wrapped_too_many_connections_is_transient() =
        assertTrue(PostgresqlMigrator().isTransientConnectionFailure(SQLException("Failed to connect", "08001", tooManyConnections())))

    @Test
    fun an_aggregated_too_many_connections_is_transient() {
        val aggregate = RuntimeException("every host refused").apply {
            addSuppressed(tooManyConnections())
            addSuppressed(tooManyConnections())
        }
        assertTrue(PostgresqlMigrator().isTransientConnectionFailure(aggregate))
    }

    @Test
    fun a_wrapped_non_transient_postgres_error_is_not_transient() =
        assertFalse(PostgresqlMigrator().isTransientConnectionFailure(RuntimeException("boom", SQLException("syntax error", "42601"))))

    private fun tooManyConnections() = SQLException("sorry, too many clients already", "53300")
}
