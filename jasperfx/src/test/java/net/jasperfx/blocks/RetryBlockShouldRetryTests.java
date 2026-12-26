package net.jasperfx.blocks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** CoreTests/Blocks/RetryBlockShouldRetryTests.cs (JasperFx v3.38.1; jasperfx#701), by name. */
class RetryBlockShouldRetryTests {
    private final SpyLogger logger = new SpyLogger();
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger terminalFailures = new AtomicInteger();

    /** A block with no pauses whose handler fails {@code failures} times. */
    private RetryBlock<String> failing(int failures, RuntimeException failure) {
        return new RetryBlock<String>(message -> {
            if (attempts.incrementAndGet() <= failures) throw failure;
        }, logger).pauses(Duration.ZERO).maximumAttempts(5);
    }

    @Test
    void a_terminal_failure_ends_the_attempt_sequence_immediately() throws Exception {
        var failure = new IllegalStateException("PRECONDITION_FAILED - unknown delivery tag");
        var caught = new AtomicReference<Throwable>();
        var block = failing(100, failure).shouldRetry(e -> false).onTerminalFailure((message, e) -> caught.set(e));
        block.post("settle-me");
        block.drain();
        assertSame(failure, caught.get());
        assertEquals(1, attempts.get());
    }

    @Test
    void the_terminal_callback_receives_the_message_and_the_exception() {
        var failure = new IllegalStateException("no such receipt handle");
        var abandoned = new AtomicReference<String>();
        var caught = new AtomicReference<Throwable>();
        failing(100, failure).shouldRetry(e -> false).onTerminalFailure((message, e) -> {
            abandoned.set(message);
            caught.set(e);
        }).postInline("settle-me");
        assertEquals("settle-me", abandoned.get());
        assertSame(failure, caught.get());
    }

    @Test
    void post_async_does_not_re_enqueue_a_terminal_failure() throws Exception {
        var block = failing(100, new IllegalStateException("terminal")).shouldRetry(e -> false)
            .onTerminalFailure((message, e) -> terminalFailures.incrementAndGet());
        block.postInline("settle-me");
        block.drain();
        assertEquals(1, attempts.get());
        assertEquals(1, terminalFailures.get());
    }

    @Test
    void a_failure_classified_as_transient_still_retries() throws Exception {
        var block = failing(2, new IllegalStateException("transient")).shouldRetry(e -> true);
        block.post("settle-me");
        block.drain();
        assertEquals(3, attempts.get());
    }

    @Test
    void exhausting_the_attempts_is_not_a_terminal_failure() throws Exception {
        var block = failing(100, new IllegalStateException("always fails")).maximumAttempts(3).shouldRetry(e -> true)
            .onTerminalFailure((message, e) -> terminalFailures.incrementAndGet());
        block.post("settle-me");
        block.drain();
        assertEquals(3, attempts.get());
        assertEquals(0, terminalFailures.get());
    }

    @Test
    void a_should_retry_predicate_that_throws_is_treated_as_transient() throws Exception {
        var block = failing(1, new IllegalStateException("transient")).shouldRetry(e -> { throw new ArithmeticException("a broken classifier"); });
        block.post("settle-me");
        block.drain();
        assertEquals(2, attempts.get());
        assertTrue(logger.logged(ArithmeticException.class));
    }

    @Test
    void a_throwing_terminal_callback_is_logged_and_swallowed() {
        failing(100, new IllegalStateException("terminal")).shouldRetry(e -> false)
            .onTerminalFailure((message, e) -> { throw new ArithmeticException("a broken hook"); })
            .postInline("settle-me");
        assertTrue(logger.logged(ArithmeticException.class));
    }

    @Test
    void no_predicate_leaves_the_pre_existing_behavior_alone() throws Exception {
        var block = failing(100, new IllegalStateException("always fails")).maximumAttempts(3);
        block.post("settle-me");
        block.drain();
        assertEquals(3, attempts.get());
    }
}
