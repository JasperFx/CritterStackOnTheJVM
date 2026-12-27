package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.await;
import static net.jasperfx.blocks.BlockTesting.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * CoreTests/Blocks/RetryBlockTests.cs (JasperFx v3.38.1), by name. {@code retry_within_threshold} is skipped there as
 * unreliable, with pauses of seconds; here it runs with short ones.
 */
class RetryBlockTests {
    /** Fails so many times, then completes. */
    private static final class SometimesFailingMessage {
        final int fails;
        final String name;
        final CountDownLatch completed = new CountDownLatch(1);
        volatile int attempts;

        SometimesFailingMessage(int fails, String name) {
            this.fails = fails;
            this.name = name;
        }

        @Override public String toString() { return "Name: " + name; }
    }

    private final SpyLogger logger = new SpyLogger();
    private final RetryBlock<SometimesFailingMessage> block = new RetryBlock<SometimesFailingMessage>(message -> {
        message.attempts++;
        if (message.attempts <= message.fails) throw new IllegalStateException("You cannot pass!");
        message.completed.countDown();
    }, logger).pauses(Duration.ofMillis(10), Duration.ofMillis(30), Duration.ofMillis(50));

    @Test
    void get_pause() {
        assertEquals(Duration.ofMillis(10), block.determinePauseTime(1));
        assertEquals(Duration.ofMillis(30), block.determinePauseTime(2));
        assertEquals(Duration.ofMillis(50), block.determinePauseTime(3));
        assertEquals(Duration.ofMillis(50), block.determinePauseTime(4));
        assertEquals(Duration.ofMillis(50), block.determinePauseTime(5));
    }

    @Test
    void run_successfully() throws Exception {
        block.post(new SometimesFailingMessage(0, "Aubrey"));
        block.drain();
        assertEquals(List.of("Completed Name: Aubrey"), logger.messages(Level.DEBUG));
    }

    @Test
    void retry_within_threshold() throws Exception {
        var message = new SometimesFailingMessage(2, "Aubrey");
        block.post(message);
        await(message.completed);
        waitFor(() -> !logger.messages(Level.DEBUG).isEmpty());
        assertEquals(2, logger.messages(Level.ERROR).size());
        assertEquals(List.of("Completed Name: Aubrey"), logger.messages(Level.DEBUG));
    }

    @Test
    void disregard_after_too_many_failures() throws Exception {
        block.post(new SometimesFailingMessage(5, "Aubrey"));
        waitFor(() -> !logger.messages(Level.INFO).isEmpty());
        assertEquals(List.of("Discarding message Name: Aubrey after 3 attempts"), logger.messages(Level.INFO));
    }

    // The JVM's own, from here on

    /** On .NET an item that fails while the block drains is dropped: its retry is a post to a completed block. */
    @Test
    void an_item_that_fails_during_a_drain_keeps_its_attempts() throws Exception {
        var message = new SometimesFailingMessage(2, "Aubrey");
        var next = new SometimesFailingMessage(0, "Jack");
        block.post(message);
        block.post(next);
        block.drain();
        assertEquals(3, message.attempts);
        assertEquals(0, message.completed.getCount());
        assertEquals(1, next.attempts);
        block.post(new SometimesFailingMessage(0, "too late"));
        assertEquals(2, logger.messages(Level.DEBUG).size());
    }

    @Test
    void a_drain_ends_when_the_attempts_do() throws Exception {
        block.post(new SometimesFailingMessage(100, "Aubrey"));
        assertTrue(block.drain(Duration.ofSeconds(10)));
        assertEquals(List.of("Discarding message Name: Aubrey after 3 attempts"), logger.messages(Level.INFO));
    }

    @Test
    void post_inline_attempts_once_on_the_caller_and_then_in_the_background() throws Exception {
        var threads = new java.util.concurrent.CopyOnWriteArrayList<Thread>();
        var inline = new RetryBlock<String>(message -> {
            threads.add(Thread.currentThread());
            if (threads.size() < 3) throw new IllegalStateException("not yet");
        }, logger).pauses(Duration.ZERO);
        inline.postInline("a");
        inline.drain();
        assertEquals(3, threads.size());
        assertEquals(Thread.currentThread(), threads.getFirst());
        assertFalse(threads.subList(1, 3).contains(Thread.currentThread()));
    }

    @Test
    void cancel_ends_the_pause_and_makes_no_further_attempt() throws Exception {
        var attempts = new AtomicInteger();
        var slow = new RetryBlock<String>(message -> {
            attempts.incrementAndGet();
            throw new IllegalStateException();
        }, logger).pauses(Duration.ZERO, Duration.ofMinutes(10));
        slow.post("a");
        waitFor(() -> attempts.get() == 1);
        assertFalse(slow.drain(Duration.ofMillis(50)));
        slow.cancel();
        assertTrue(slow.drain(Duration.ofSeconds(10)));
        assertEquals(1, attempts.get());
        slow.postInline("b");
        assertEquals(1, attempts.get());
    }
}
