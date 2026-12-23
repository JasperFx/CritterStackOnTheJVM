package net.jasperfx.marten.test

import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.Outcome
import net.jasperfx.weasel.StoreObserver
import net.jasperfx.weasel.schema.MigrationLogger
import java.sql.SQLException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Consumer

/**
 * Writes the SQL a store sends to the test's output, and keeps it for assertions: Marten.Testing's
 * `TestOutputMartenLogger`. It is a [StoreObserver] (`StoreOptions.builder(…).observer(logger)`), so it sees each
 * composite once per round trip, reads and writes alike, as the text the driver receives.
 *
 * **It never writes a bound value.** A composite's text holds a `?` for every value. Marten's logger prints each
 * parameter under the command; this one does not, and a failure is written as its exception class, its SQLSTATE and
 * the server's primary message only, never the detail line, which can quote a key.
 *
 * It is also a [MigrationLogger] (`.migrationLogger(logger)`), keeping the DDL of schema changes apart from the
 * composites, as Marten's `SchemaChange` does.
 *
 * A [StoreFixture] attaches one to its store with [echo] off: it records, and a test turns the output on for itself.
 */
class TestSqlLogger @JvmOverloads constructor(
    /** Where the lines go when [echo] is on. Standard output by default, which the test runner captures per test. */
    private val output: Consumer<String> = Consumer { line -> println(line) },
    /** Write each line to the output as well as recording it. On by default for a logger a test builds itself. */
    @Volatile var echo: Boolean = true,
) : StoreObserver, MigrationLogger {
    private val composites = CopyOnWriteArrayList<String>()
    private val schemaChanges = CopyOnWriteArrayList<String>()
    private val failed = CopyOnWriteArrayList<String>()

    /** Every composite sent since the last [clear], in order: one entry per round trip. */
    fun statements(): List<String> = ArrayList(composites)

    /** The recorded composites as one text, a line each: Marten's `ExecutedSql()`. */
    fun executedSql(): String = composites.joinToString("\n")

    /** The DDL statements of schema changes since the last [clear]. */
    fun schemaChanges(): List<String> = ArrayList(schemaChanges)

    /** One line per failed attempt since the last [clear]. */
    fun failures(): List<String> = ArrayList(failed)

    /** Forget what was recorded. [MartenExtension] calls it before each test of a shared store. */
    fun clear() {
        composites.clear()
        schemaChanges.clear()
        failed.clear()
    }

    override fun executing(sql: String) {
        composites.add(sql)
        if (echo) output.accept(sql)
    }

    override fun flushed(kind: CommandKind, pages: Int, operations: Int) {
        if (echo) output.accept("-- sent $operations operation(s) in $pages round trip(s)")
    }

    override fun attemptFailed(kind: CommandKind, attempt: Int, outcome: Outcome, failure: Throwable) {
        val line = "-- attempt $attempt failed (" + outcome + "): " + describe(failure)
        failed.add(line)
        if (echo) output.accept(line)
    }

    override fun sqlExecuted(sql: String) {
        schemaChanges.add(sql)
        if (echo) {
            output.accept("-- schema change:")
            output.accept(sql)
        }
    }

    internal companion object {
        /** The failure without anything a value could be in: its class, and for a database error its state and primary message. */
        fun describe(failure: Throwable): String {
            var cause: Throwable? = failure
            while (cause != null && cause !is SQLException) cause = cause.cause
            val sql = cause as SQLException? ?: return failure.javaClass.name
            val server = (sql as? org.postgresql.util.PSQLException)?.serverErrorMessage
            val primary = server?.message
            return failure.javaClass.name + " [" + (sql.sqlState ?: "no SQLSTATE") + "]" + (if (primary != null) " $primary" else "")
        }
    }
}
