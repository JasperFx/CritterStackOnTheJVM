package net.jasperfx.weasel

import org.postgresql.jdbc.PgStatement
import java.sql.SQLException
import java.sql.Statement

/**
 * A limit on one statement, enforced by the driver: Marten's `CommandTimeout` (Npgsql's, which is also the client's).
 * pgJDBC starts a timer when the statement is executed and, when it runs out, sends a cancel request on a second
 * socket; the server ends the statement with SQLSTATE 57014 and the connection stays usable.
 *
 * Why the driver's timer and not a server `statement_timeout` (`docs/marten/SESSIONS.md`): the limit differs per
 * session, so a server setting would have to be sent with every composite as one more statement (`set_config(…,
 * true)`), it would outlive the composite in a transaction the caller owns, and it would bound each statement of a
 * composite apart, never the round trip the caller waits for. The timer adds nothing to the wire.
 *
 * JDBC's `setQueryTimeout` takes whole seconds. pgJDBC's own statement takes milliseconds, so the limit is exact when
 * the statement is pgJDBC's or unwraps to it (HikariCP's does), and rounded UP to a second otherwise.
 */
object CommandTimeouts {
    /** Limit [statement] to [millis]; 0 or less sets nothing. */
    @JvmStatic
    @Throws(SQLException::class)
    fun apply(statement: Statement, millis: Long) {
        if (millis <= 0) return
        if (statement is PgStatement) {
            statement.setQueryTimeoutMs(millis)
            return
        }
        val unwrapped = try {
            if (statement.isWrapperFor(PgStatement::class.java)) statement.unwrap(PgStatement::class.java) else null
        } catch (_: SQLException) {
            null
        }
        if (unwrapped != null) unwrapped.setQueryTimeoutMs(millis) else statement.queryTimeout = seconds(millis)
    }

    /** [millis] as whole seconds, rounded up: never 0, which would mean no limit. */
    @JvmStatic
    fun seconds(millis: Long): Int = ((millis + 999) / 1000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
}
