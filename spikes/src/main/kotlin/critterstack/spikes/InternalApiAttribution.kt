package critterstack.spikes

import critterstack.weasel.*

import critterstack.storage.*

import org.postgresql.core.Field
import org.postgresql.core.ResultCursor
import org.postgresql.core.ResultHandlerBase
import org.postgresql.core.Tuple
import org.postgresql.jdbc.PgConnection
import java.sql.Connection
import java.sql.SQLException

/**
 * Q2 reshape option, an EXPERIMENT: run the same composite through pgJDBC's public-but-internal
 * `QueryExecutor.execute(Query, ParameterList, ResultHandler, ...)` with our own handler. PostgreSQL answers each
 * sub-statement with CommandComplete before the ErrorResponse of the failing one, and pgJDBC calls
 * `handleCommandStatus`/`handleResultRows` for each, so the number of completions before `handleError` IS the failing
 * statement's index. The public `PreparedStatement` path keeps the same count in a private `StatementResultHandler`
 * and throws it away.
 *
 * `org.postgresql.core` is exported (no JPMS restriction), but it is not a supported API.
 */
object InternalApiAttribution {
    private class Counting : ResultHandlerBase() {
        var completed = 0
        var failedAt = -1
        override fun handleResultRows(fromQuery: org.postgresql.core.Query, fields: Array<Field>, tuples: MutableList<Tuple>, cursor: ResultCursor?) { completed++ }
        override fun handleCommandStatus(status: String, updateCount: Long, insertOID: Long) { completed++ }
        override fun handleWarning(warning: java.sql.SQLWarning) {}
        override fun handleError(error: SQLException) { if (failedAt < 0) failedAt = completed; super.handleError(error) }
    }

    /** Opens its own connection, runs the page in a transaction, rolls back, and returns the failing statement index. */
    fun failingStatementIndex(page: OperationPage, connect: () -> Connection = { DirectConnect.open() }): Int {
        connect().use { c ->
            c.autoCommit = false
            val pg = c.unwrap(PgConnection::class.java)
            val qe = pg.queryExecutor
            val cached = qe.createQuery(page.sql, false, true)
            val params = cached.query.createParameterList()
            page.builder.bindTo(params)
            val h = Counting()
            try {
                qe.execute(cached.query, params, h, 0, 0, 0)
                h.handleCompletion()
            } catch (_: SQLException) {
            } finally {
                qe.releaseQuery(cached)
                c.rollback()
            }
            return h.failedAt
        }
    }
}

/** Direct connection used by experiments in main (tests set the URL). */
object DirectConnect {
    @Volatile var url: String = "jdbc:postgresql://localhost:15432/${System.getenv("SPIKE_DATABASE")?.takeIf { it.isNotBlank() } ?: "spike"}?user=postgres&password=postgres"
    fun open(): Connection = java.sql.DriverManager.getConnection(url)
}
