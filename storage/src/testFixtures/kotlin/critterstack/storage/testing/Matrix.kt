package critterstack.storage.testing

import critterstack.weasel.testing.*
import critterstack.weasel.*

import critterstack.storage.*
import org.postgresql.util.PSQLException
import java.sql.Connection
import java.sql.SQLException

/** Records one row of the Q3 error matrix. */
object Matrix {
    fun chain(t: Throwable): String {
        val parts = ArrayList<String>()
        var cur: Throwable? = t
        var depth = 0
        val seen = HashSet<Throwable>()
        while (cur != null && depth < 8 && seen.add(cur)) {
            val sem = (cur as? PSQLException)?.serverErrorMessage != null
            val state = (cur as? SQLException)?.sqlState
            parts.add(cur.javaClass.simpleName + (state?.let { "($it${if (sem) ", SEM" else ""})" } ?: ""))
            val next = (cur as? SQLException)?.nextException
            if (next != null && next !== cur.cause) parts.add("next→" + next.javaClass.simpleName + "(" + next.sqlState + ")")
            cur = cur.cause
            depth++
        }
        return parts.joinToString(" → ")
    }

    fun after(c: Connection?): String {
        if (c == null) return "n/a"
        val closed = runCatching { c.isClosed }.getOrElse { "threw" }
        val valid = runCatching { c.isValid(2) }.getOrElse { "threw ${it.javaClass.simpleName}" }
        val next = runCatching { c.createStatement().use { it.execute("select 1") }; "ok" }.getOrElse { e -> "${(e as? SQLException)?.sqlState ?: e.javaClass.simpleName}" }
        return "isClosed=$closed, isValid=$valid, next stmt: $next"
    }

    fun fresh(): String = runCatching { Db.connect().use { it.createStatement().use { s -> s.execute("select 1") } }; "yes" }.getOrElse { "no: ${it.message}" }

    fun outcomes(e: Throwable, phase: Phase): String {
        val parity = WriteRetryClassifier.classify(e, phase, WriteRetryRules.MartenParity, true)
        val beyond = WriteRetryClassifier.classify(e, phase, WriteRetryRules.BeyondMarten, true)
        val read = ReadRetryClassifier.shouldRetry(e)
        return "$parity / $beyond / ${if (read) "retry" else "no"}"
    }

    @Volatile private var header = false

    fun row(failure: String, e: Throwable, phase: Phase, conn: Connection?, extra: String = "") {
        if (!header) {
            header = true
            Results.line("q3", "| failure | exception chain | SQLSTATE | SEM | message | connection afterwards | fresh connection works | write: parity / beyond-Marten · read | notes |")
            Results.line("q3", "|---|---|---|---|---|---|---|---|---|")
        }
        val state = (e as? SQLException)?.sqlState
        val sem = (e as? PSQLException)?.serverErrorMessage != null
        val msg = (e.message ?: "").replace("\n", " ").replace("|", "/").take(110)
        Results.line("q3", "| $failure | ${chain(e)} | $state | ${if (sem) "yes" else "no"} | $msg | ${after(conn)} | ${fresh()} | ${outcomes(e, phase)} | $extra |")
    }
}
