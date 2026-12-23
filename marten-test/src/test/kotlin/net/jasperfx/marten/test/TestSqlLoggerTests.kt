package net.jasperfx.marten.test

import net.jasperfx.marten.StoreOptions
import net.jasperfx.marten.testing.DocumentTesting
import net.jasperfx.weasel.CommandKind
import net.jasperfx.weasel.Outcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The test logger (Marten.Testing's `TestOutputMartenLogger`): each composite's SQL, once per round trip, and never
 * a bound value.
 */
class TestSqlLoggerTests : OneOffConfigurationsContext("marten_test_logger") {
    private val lines = CopyOnWriteArrayList<String>()
    private val logger = TestSqlLogger({ line -> lines.add(line) })

    private fun storeWithLogger() = storeOptions { options: StoreOptions.Builder ->
        options.registerDocumentType(Declared::class.java).observer(logger).migrationLogger(logger)
    }

    @Test
    fun each_composite_is_written_once_per_round_trip_reads_and_writes_alike() {
        storeWithLogger()
        val document = Declared(name = "warm-up")
        DocumentTesting.store(session, document)
        session.saveChanges()
        logger.clear(); lines.clear()

        val requests = SessionRequests.during(session) {
            DocumentTesting.store(session, Declared(name = "one"))
            DocumentTesting.store(session, Declared(name = "two"))
            session.saveChanges()
            session.load(Declared::class.java, document.id)
        }

        val statements = logger.statements()
        assertEquals(2, statements.size, "one composite for the save of two documents, one for the load:\n" + logger.executedSql())
        assertEquals(2, requests, "the logger sees what the session counts")
        assertTrue(statements[0].startsWith("insert into"), statements[0])
        assertTrue(statements[0].contains(";"), "the two upserts travel as one composite: " + statements[0])
        assertTrue(statements[1].startsWith("select d.data from"), statements[1])
        assertEquals(statements, lines.filter { !it.startsWith("--") }, "what is recorded is what is written to the output")
        assertTrue(lines.contains("-- sent 2 operation(s) in 1 round trip(s)"), lines.toString())
    }

    @Test
    fun a_bound_value_is_never_written() {
        storeWithLogger()
        val secret = "s3cret-" + UUID.randomUUID()
        val document = Declared(name = secret)
        DocumentTesting.store(session, document)
        session.saveChanges()
        session.load(Declared::class.java, document.id)

        val everything = logger.executedSql() + "\n" + lines.joinToString("\n") + "\n" + logger.schemaChanges().joinToString("\n")
        assertFalse(everything.contains(secret), "a document's content is a bound value")
        assertFalse(everything.contains(document.id.toString()), "and so is its id")
        assertTrue(logger.statements().all { it.contains("?") }, "every value is a placeholder:\n" + logger.executedSql())
    }

    @Test
    fun a_failure_is_written_as_its_class_state_and_primary_message_without_the_detail() {
        storeWithLogger()
        val id = UUID.randomUUID()
        DocumentTesting.store(session, Declared(id, "first"))
        session.saveChanges()
        logger.clear(); lines.clear()

        // a plain insert of the same key: the server's detail line quotes the key, "Key (id)=(…) already exists."
        session.queueSqlCommand("insert into marten_test_logger.mt_doc_declared (id, data) values (?, '{}'::jsonb)", id)
        val failure = assertThrows(Exception::class.java) { session.saveChanges() }
        var cause: Throwable? = failure
        while (cause != null && cause !is SQLException) cause = cause.cause
        assertTrue((cause as SQLException).message!!.contains(id.toString()), "the driver's own message does quote the key: " + cause.message)

        val failures = logger.failures()
        assertEquals(1, failures.size, failures.toString())
        assertTrue(failures[0].contains("[23505]"), failures[0])
        assertTrue(failures[0].contains("duplicate key value violates unique constraint"), failures[0])
        assertFalse(failures[0].contains(id.toString()), "the detail line is left out: " + failures[0])
        assertFalse(lines.joinToString("\n").contains(id.toString()))
    }

    @Test
    fun a_failure_that_is_not_the_databases_is_written_as_its_class_alone() {
        logger.attemptFailed(CommandKind.UnitOfWork, 1, Outcome.NotStarted, IllegalStateException("holds customer 4711"))
        assertEquals(listOf("-- attempt 1 failed (NotStarted): java.lang.IllegalStateException"), logger.failures())
    }

    @Test
    fun schema_changes_are_kept_apart_from_the_composites() {
        storeWithLogger()
        DocumentTesting.store(session, Declared(name = "creates the table"))
        session.saveChanges()

        assertTrue(logger.schemaChanges().any { it.contains("mt_doc_declared") }, logger.schemaChanges().toString())
        assertFalse(logger.statements().any { it.contains("create table", ignoreCase = true) }, logger.executedSql())
        assertTrue(lines.contains("-- schema change:"))
    }

    @Test
    fun with_echo_off_it_records_and_writes_nothing() {
        logger.echo = false
        storeWithLogger()
        DocumentTesting.store(session, Declared(name = "quiet"))
        session.saveChanges()
        assertTrue(logger.statements().isNotEmpty())
        assertEquals(emptyList<String>(), lines.toList())
    }

    @Test
    fun clear_forgets_what_was_recorded() {
        storeWithLogger()
        DocumentTesting.store(session, Declared(name = "x"))
        session.saveChanges()
        logger.clear()
        assertEquals(emptyList<String>(), logger.statements())
        assertEquals(emptyList<String>(), logger.schemaChanges())
        assertEquals("", logger.executedSql())
    }
}
