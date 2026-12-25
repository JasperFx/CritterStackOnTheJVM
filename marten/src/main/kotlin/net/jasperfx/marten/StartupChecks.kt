package net.jasperfx.marten

import net.jasperfx.marten.events.schema.EventFunctions
import net.jasperfx.weasel.CommandBuilder
import java.sql.Connection

/** A store's startup check failed. The message says which setting to change, and where. */
open class StoreStartupCheckException(message: String) : IllegalStateException(message)

/**
 * The default write retry rules need the server to end an abandoned session, and neither
 * `idle_in_transaction_session_timeout` nor `tcp_user_timeout` is set.
 */
class SessionTimeoutNotConfiguredException(message: String) : StoreStartupCheckException(message)

/**
 * What a store checks about its database before it migrates or uses it, in one round trip: **the session timeout.** [WriteRetryRuleSet.BEYOND_MARTEN] (the default) retries a unit of work whose connection
 *    died before the commit was sent. After a network partition the old backend sits idle in its transaction, holding
 *    its row locks, until the server ends it, so the retry is only safe to wait for when the server has
 *    `idle_in_transaction_session_timeout`, or the connection `tcp_user_timeout` (TCP keepalives do not help; spike 1).
 *    With neither, the check fails naming both. Under [WriteRetryRuleSet.MARTEN_PARITY] it is not made.
 *
 * The same round trip reads the forms of `mt_quick_append_events` the events schema holds. A form other than the
 * store's own stops nothing (#43): the store's migration replaces it, as Marten's does, and a failed assert says
 * which .NET settings give the form this store needs ([StartupCheckMessages.otherForm]).
 */
internal object StartupChecks {
    /** What the checks read. Kept apart from the judgement so that the messages can be tested without a database. */
    class Findings(
        val idleInTransactionSessionTimeout: String?,
        val tcpUserTimeout: String?,
        /** Every `mt_quick_append_events` in the events schema: its identity arguments and its result type. */
        val quickAppendForms: List<QuickAppendForm>,
    )

    class QuickAppendForm(val arguments: String, val result: String)

    /** Read [Findings] on [conn]: two statements, one round trip. */
    fun read(conn: Connection, options: StoreOptions): Findings {
        val builder = CommandBuilder()
        builder.append("select current_setting('idle_in_transaction_session_timeout', true), current_setting('tcp_user_timeout', true)")
        builder.startNewCommand()
        builder.append("select pg_get_function_identity_arguments(p.oid), pg_get_function_result(p.oid) from pg_proc p ")
            .append("join pg_namespace n on n.oid = p.pronamespace where n.nspname = ").appendParameter(options.events.databaseSchemaName)
            .append(" and p.proname = ").appendParameter(EventFunctions.QUICK_APPEND)
        conn.prepareStatement(builder.compose(null)).use { ps ->
            ps.queryTimeout = queryTimeoutSeconds(options)
            builder.bind(ps)
            check(ps.execute())
            var idle: String? = null
            var tcp: String? = null
            ps.resultSet.use { rs ->
                if (rs.next()) {
                    idle = rs.getString(1)
                    tcp = rs.getString(2)
                }
            }
            check(ps.moreResults)
            val forms = ArrayList<QuickAppendForm>()
            ps.resultSet.use { rs -> while (rs.next()) forms += QuickAppendForm(rs.getString(1), rs.getString(2)) }
            return Findings(idle, tcp, forms)
        }
    }

    /**
     * Throw the failed check. Only the session timeout stops a store: a function in another form is migrated, not
     * refused (#43).
     */
    fun assertPassed(findings: Findings, options: StoreOptions) {
        sessionTimeoutFailure(findings, options)?.let { throw SessionTimeoutNotConfiguredException(it) }
    }

    /** The message of the session timeout check, or null when it passes. */
    fun sessionTimeoutFailure(findings: Findings, options: StoreOptions): String? = StartupCheckMessages.sessionTimeout(findings, options)

    /** A statement timeout in whole seconds, as JDBC takes it: never 0, which would mean none. */
    fun queryTimeoutSeconds(options: StoreOptions): Int =
        ((options.commandTimeout.toMillis() + 999) / 1000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
}
