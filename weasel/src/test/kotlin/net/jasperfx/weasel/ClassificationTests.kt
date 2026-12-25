package net.jasperfx.weasel


import net.jasperfx.ConcurrencyException
import net.jasperfx.events.EventStreamUnexpectedMaxEventIdException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import org.postgresql.util.ServerErrorMessage
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.sql.BatchUpdateException
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import java.util.concurrent.TimeoutException

/**
 * Step 4: Marten's `CoreTests/write_retry_classification.cs` and `read_retry_classification.cs`, ported to synthetic
 * pgJDBC/Hikari exception graphs. Shapes are the ones measured in the step-3 error matrix.
 */
class ClassificationTests {
    companion object {
        /** A server ErrorResponse, as pgJDBC builds it (fields are `<type char><value>\0`). */
        fun server(sqlState: String, message: String = "boom", severity: String = "ERROR"): PSQLException =
            PSQLException(ServerErrorMessage("S$severity\u0000V$severity\u0000C$sqlState\u0000M$message\u0000"))

        /** pgJDBC's read timeout: 08006 wrapping SocketTimeoutException, connection aborted. */
        fun readTimeout() = PSQLException("An I/O error occurred while sending to the backend.", PSQLState.CONNECTION_FAILURE, SocketTimeoutException("Read timed out"))

        /** A broken socket mid-call. */
        fun ioFailure() = PSQLException("An I/O error occurred while sending to the backend.", PSQLState.CONNECTION_FAILURE, java.io.EOFException())

        /** Hikari's pool-exhaustion exception (no SQLSTATE while the DB is healthy). */
        fun poolExhausted() = SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 510ms")

        /** Hikari's timeout while the DB is down: carries 08001 and chains the connect failure (the §3 trap). */
        fun poolCannotConnect(): SQLTransientConnectionException {
            val connect = PSQLException("Connection to localhost:16432 refused.", PSQLState.CONNECTION_UNABLE_TO_CONNECT, SocketException("Connection refused"))
            return SQLTransientConnectionException("HikariPool-2 - Connection is not available", "08001", connect).also { it.nextException = connect }
        }

        fun safe(e: Throwable) = WriteRetryClassifier.isSafeToRetry(e)
    }

    // ---- write_retry_classification ----

    @ParameterizedTest
    @ValueSource(strings = ["40001"])
    fun a_stale_snapshot_failure_is_never_replayed(state: String) = assertFalse(safe(server(state)))

    @Test
    fun one_stale_snapshot_failure_poisons_an_otherwise_retryable_aggregate() =
        assertFalse(safe(AggregateFailureException(listOf(server("40P01"), server("40001")))))

    @ParameterizedTest
    @ValueSource(strings = ["40P01", "40000", "53000", "53300", "53200", "53100", "53400", "55P03", "55006", "55000", "57P03", "58000", "58030"])
    fun server_reported_and_transient_is_safe_to_retry(state: String) = assertTrue(safe(server(state)))

    /** Npgsql calls these transient; every one means the connection was going away, when a COMMIT can be in flight. */
    @ParameterizedTest
    @ValueSource(strings = ["08000", "08003", "08006", "08001", "08004", "08007", "57P01", "57P02", "57P05"])
    fun transient_to_the_driver_but_outcome_unknown_is_not_retried(state: String) {
        assertFalse(safe(server(state, severity = "FATAL")))
        assertFalse(safe(PSQLException("client side", PSQLState.entries.firstOrNull { it.state == state } ?: PSQLState.CONNECTION_FAILURE)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["23505", "23503", "23502", "42601", "42P01", "42703", "22P02", "25P02", "40003", "57014", "3D000"])
    fun deterministic_failures_are_not_retried(state: String) = assertFalse(safe(server(state)))

    @Test
    fun a_read_timeout_is_not_retried() = assertFalse(safe(readTimeout()))

    @Test
    fun pool_exhaustion_parity_is_not_retried_but_on_the_jvm_it_is_distinguishable_from_a_read_timeout() {
        // Marten's .NET test pins "not retried, because it cannot be told apart from a read timeout". On the JVM it CAN
        // be told apart, by type AND call site: Hikari throws SQLTransientConnectionException from getConnection().
        assertFalse(safe(poolExhausted()))
        assertEquals(Outcome.Unknown, WriteRetryClassifier.classify(poolExhausted(), Phase.Acquire, WriteRetryRules.MartenParity, true))
        assertEquals(Outcome.NotStarted, WriteRetryClassifier.classify(poolExhausted(), Phase.Acquire, WriteRetryRules.BeyondMarten, true))
        // Anywhere else it is no longer "nothing was sent"; before commit() it is still provably uncommitted.
        assertEquals(Outcome.DiedUncommitted, WriteRetryClassifier.classify(poolExhausted(), Phase.Execute, WriteRetryRules.BeyondMarten, true))
        assertEquals(Outcome.Unknown, WriteRetryClassifier.classify(poolExhausted(), Phase.Commit, WriteRetryRules.BeyondMarten, true))
        // And the read timeout stays Unknown under either rule set when it happens during commit().
        assertEquals(Outcome.Unknown, WriteRetryClassifier.classify(readTimeout(), Phase.Commit, WriteRetryRules.BeyondMarten, true))
    }

    @Test
    fun hikari_carrying_08001_is_classified_by_type_and_call_site_not_by_sqlstate() {
        val e = poolCannotConnect()
        assertEquals("08001", e.sqlState)
        // The chained connect failure is an 08001 PSQLException with a SocketException: under parity this is Unknown.
        assertEquals(Outcome.Unknown, WriteRetryClassifier.classify(e, Phase.Acquire, WriteRetryRules.MartenParity, true))
        // Beyond-Marten: anything thrown by getConnection() is NotStarted, whatever the chain says; nothing was sent.
        assertEquals(Outcome.NotStarted, WriteRetryClassifier.classify(e, Phase.Acquire, WriteRetryRules.BeyondMarten, true))
        // The same object anywhere else is not "nothing sent".
        assertEquals(Outcome.Unknown, WriteRetryClassifier.classify(e, Phase.Commit, WriteRetryRules.BeyondMarten, true))
    }

    @Test
    fun a_deterministic_answer_to_the_connect_itself_is_not_retried() {
        val auth = SQLTransientConnectionException("HikariPool-3 - Connection is not available", "28P01", server("28P01", "password authentication failed", "FATAL"))
        assertEquals(Outcome.Deterministic, WriteRetryClassifier.classify(auth, Phase.Acquire, WriteRetryRules.BeyondMarten, true))
        val busy = SQLTransientConnectionException("HikariPool-3", "57P03", server("57P03", "the database system is starting up", "FATAL"))
        assertEquals(Outcome.NotStarted, WriteRetryClassifier.classify(busy, Phase.Acquire, WriteRetryRules.BeyondMarten, true))
    }

    @Test
    fun the_default_rules_are_beyond_marten() {
        assertSame(WriteRetryRules.BeyondMarten, WriteRetryRules.Default)
        assertSame(WriteRetryRules.BeyondMarten, RetryPolicy().rules)
    }

    @Test
    fun a_timeout_before_commit_gets_one_replay_a_connection_death_gets_the_whole_budget() {
        val p = RetryPolicy(baseDelayMs = 0)
        var attempts = 0
        val ctx = AttemptContext().also { it.reset(ownsTransaction = true) }
        runCatching { p.runWrite(ctx) { attempts++; ctx.phase = Phase.Execute; throw readTimeout() } }
        assertEquals(2, attempts)
        attempts = 0; ctx.reset(ownsTransaction = true)
        runCatching { p.runWrite(ctx) { attempts++; ctx.phase = Phase.Execute; throw ioFailure() } }
        assertEquals(4, attempts)
        attempts = 0; ctx.reset(ownsTransaction = true)
        runCatching { p.runWrite(ctx) { attempts++; ctx.phase = Phase.Commit; throw ioFailure() } }
        assertEquals(1, attempts) // never during commit()
    }

    @Test
    fun raw_io_failures_are_not_retried() {
        assertFalse(safe(IOException("broken pipe")))
        assertFalse(safe(SocketException("Connection reset")))
        assertFalse(safe(PSQLException("no inner", PSQLState.CONNECTION_FAILURE)))
        assertFalse(safe(ioFailure()))
    }

    @Test
    fun the_real_cause_is_found_through_our_own_wrapper() {
        assertTrue(safe(CommandException("wrapped", server("40P01"))))
        assertFalse(safe(CommandException("wrapped", readTimeout())))
    }

    @Test
    fun a_postprocess_failure_with_no_driver_error_is_retried_like_martens_own_wrapper() {
        // MartenCommandException / EventLoaderException with no server or wire error: the batch came back, our own
        // result handling threw, and the executor rolled back, so the outcome is known.
        assertTrue(safe(CommandException("reader misaligned", null)))
        assertTrue(safe(CommandException("reader misaligned", IllegalStateException())))
    }

    @Test
    fun an_aggregate_retries_only_when_every_inner_failure_is_safe() {
        assertTrue(safe(AggregateFailureException(listOf(server("40P01"), server("55P03")))))
        assertFalse(safe(AggregateFailureException(listOf(server("40P01"), readTimeout()))))
        assertFalse(safe(AggregateFailureException(emptyList())))
    }

    @Test
    fun domain_exceptions_are_not_retried() {
        assertFalse(safe(ConcurrencyException("version moved")))
        assertFalse(safe(DocumentAlreadyExistsException("dup", server("23505"))))
        assertFalse(safe(EventStreamUnexpectedMaxEventIdException("a stream", null, 2L, 3L, server("MT003"))))
        assertFalse(safe(ConcurrentUpdateException("40001", server("40001"))))
    }

    // ---- JVM-specific graph shapes ----

    @Test
    fun a_25P02_chained_to_a_retryable_cause_is_still_not_retried() {
        // pgJDBC chains 25P02 to the transaction's first error with initCause. The walk sees the 40P01, but the
        // 25P02 itself is not on the allowlist, so the result is Deterministic. This is what stops a caller-owned
        // transaction from being replayed into "transaction unusable" (baseline §4.7's suspected Marten bug).
        val first = server("40P01")
        val after = server("25P02").also { it.initCause(first) }
        assertFalse(safe(after))
    }

    @Test
    fun a_backend_killed_by_admin_chains_the_08006_as_next_exception() {
        // Measured shape (step 3): PSQLException(57P01, SEM) with nextException 08006.
        val e = server("57P01", "terminating connection due to administrator command", "FATAL")
        e.nextException = ioFailure()
        assertEquals(Outcome.Unknown, WriteRetryClassifier.classify(e, Phase.Execute, WriteRetryRules.MartenParity, true))
        assertEquals(Outcome.DiedUncommitted, WriteRetryClassifier.classify(e, Phase.Execute, WriteRetryRules.BeyondMarten, true))
        assertEquals(Outcome.Unknown, WriteRetryClassifier.classify(e, Phase.Commit, WriteRetryRules.BeyondMarten, true))
        assertEquals(Outcome.Unknown, WriteRetryClassifier.classify(e, Phase.Execute, WriteRetryRules.BeyondMarten, ownsTransaction = false))
    }

    @Test
    fun batch_update_exception_is_walked_through_next_exception() {
        val bue = BatchUpdateException("Batch entry 0 was aborted", "40P01", 0, IntArray(0))
        bue.nextException = server("40P01")
        assertTrue(safe(bue))
        val bad = BatchUpdateException("Batch entry 0 was aborted", "40001", 0, IntArray(0))
        bad.nextException = server("40001")
        assertFalse(safe(bad))
    }

    @Test
    fun a_client_side_driver_refusal_is_deterministic_not_a_wire_failure() {
        // 22023 "PreparedStatement can have at most 65,535 parameters" is raised before anything is sent.
        val e = PSQLException("PreparedStatement can have at most 65,535 parameters", PSQLState.INVALID_PARAMETER_VALUE)
        assertEquals(Outcome.Deterministic, WriteRetryClassifier.classify(e, Phase.Execute, WriteRetryRules.BeyondMarten, true))
    }

    @Test
    fun a_wire_failure_mixed_with_a_stale_snapshot_never_replays_even_beyond_marten() {
        val agg = AggregateFailureException(listOf(server("40001"), ioFailure()))
        assertEquals(Outcome.StaleSnapshot, WriteRetryClassifier.classify(agg, Phase.Execute, WriteRetryRules.BeyondMarten, true))
    }

    // ---- read_retry_classification ----

    private fun attemptsFor(e: Throwable): Int {
        val p = RetryPolicy(baseDelayMs = 0)
        var attempts = 0
        val thrown = runCatching { p.runRead { attempts++; throw e } }.exceptionOrNull()
        assertSame(e, thrown)
        return attempts
    }

    @Test fun a_read_timeout_is_not_retried_on_reads() = assertEquals(1, attemptsFor(readTimeout()))
    @Test fun a_read_timeout_wrapped_by_us_is_not_retried() = assertEquals(1, attemptsFor(CommandException("x", readTimeout())))
    @Test fun a_server_side_statement_timeout_is_not_retried() = assertEquals(1, attemptsFor(server("57014", "canceling statement due to statement timeout")))
    @Test fun a_server_side_statement_timeout_wrapped_by_us_is_not_retried() = assertEquals(1, attemptsFor(CommandException("x", server("57014"))))
    @Test fun a_timeout_inside_an_aggregate_is_not_retried() =
        assertEquals(1, attemptsFor(CommandException("x", AggregateFailureException(listOf(RuntimeException("unrelated"), readTimeout())))))
    @Test fun pool_exhaustion_is_a_timeout_on_reads() = assertEquals(1, attemptsFor(poolExhausted()))
    @Test fun a_java_timeout_exception_is_not_retried() = assertEquals(1, attemptsFor(CommandException("x", TimeoutException())))

    @Test
    fun other_driver_failures_are_still_retried() {
        assertEquals(4, attemptsFor(PSQLException("no inner", PSQLState.CONNECTION_FAILURE)))
        assertEquals(4, attemptsFor(server("40P01")))
        assertEquals(4, attemptsFor(ioFailure()))
    }

    @Test
    fun other_class_57_failures_are_still_retried() {
        assertEquals(4, attemptsFor(server("57P01", severity = "FATAL")))
        assertEquals(4, attemptsFor(server("57P02", severity = "FATAL")))
    }

    @Test fun other_failures_wrapped_by_us_are_still_retried() = assertEquals(4, attemptsFor(CommandException("x", PSQLException("no inner", PSQLState.CONNECTION_FAILURE))))

    @Test
    fun domain_exceptions_are_never_retried_on_reads() {
        assertEquals(1, attemptsFor(ConcurrencyException("x")))
        assertEquals(1, attemptsFor(IllegalStateException("There is no next result to read over.")))
    }

    @Test
    fun read_delays_are_50_100_200_ms_with_no_jitter() {
        val delays = ArrayList<Long>()
        val p = RetryPolicy(sleeper = { delays.add(it) })
        runCatching { p.runRead<Unit> { throw server("40P01") } }
        assertEquals(listOf(50L, 100L, 200L), delays)
    }

    // ---- Bug_5585: a fresh failure list per attempt ----

    @Test
    fun the_failure_from_one_attempt_never_leaks_into_the_next() {
        // The executor clears uow.failures at the start of every attempt and an aggregate COPIES the list, so a second
        // attempt failing the same way throws one exception, not an aggregate of two (#5585).
        val failures = ArrayList<Throwable>()
        failures.add(ConcurrencyException("attempt 1"))
        val agg = AggregateFailureException(ArrayList(failures))
        failures.clear()
        assertEquals(1, agg.failures.size)
    }
}
