package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.await;
import static net.jasperfx.blocks.BlockTesting.join;
import static net.jasperfx.blocks.BlockTesting.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** CoreTests/Blocks/BlockErrorHandlingTests.cs (JasperFx v3.38.1; jasperfx#506), by name. */
class BlockErrorHandlingTests {
    @Test
    void on_error_receives_the_item_and_exception_and_the_loop_survives() throws Exception {
        record Failure(String item, Throwable e) { }
        var failures = new CopyOnWriteArrayList<Failure>();
        var processed = new CopyOnWriteArrayList<String>();
        var block = new Block<String>(item -> {
            if (item.equals("poison")) throw new ArithmeticException("boom");
            processed.add(item);
        });
        block.onError((item, e) -> failures.add(new Failure(item, e)));
        block.post("first");
        block.post("poison");
        block.post("second");
        block.waitForCompletion();
        assertEquals(List.of("first", "second"), processed);
        assertEquals(1, failures.size());
        assertEquals("poison", failures.getFirst().item());
        assertInstanceOf(ArithmeticException.class, failures.getFirst().e());
        assertNull(block.failure());
        assertEquals(0, block.count());
    }

    @Test
    void a_throwing_error_callback_faults_the_block_and_post_throws() throws Exception {
        var faulted = new CountDownLatch(1);
        var told = new AtomicReference<Throwable>();
        var calls = new AtomicInteger();
        var block = new Block<String>(item -> { throw new ArithmeticException("action"); });
        block.onError((item, e) -> {
            // The block tells the callback of its own failure too, with no item
            if (calls.incrementAndGet() == 1) throw new ClassCastException("error handling is broken too");
            assertNull(item);
            told.set(e);
            faulted.countDown();
        });
        block.post("poison");
        await(faulted);
        var failure = block.failure();
        assertSame(failure, told.get());
        assertInstanceOf(ArithmeticException.class, failure.getCause());
        assertInstanceOf(ClassCastException.class, failure.getSuppressed()[0]);
        var thrown = assertThrows(IllegalStateException.class, () -> block.post("after the fault"));
        assertSame(failure, thrown.getCause());
    }

    @Test
    void fault_releases_a_producer_blocked_on_a_full_bounded_channel() throws Exception {
        var letTheActionFinish = new CountDownLatch(1);
        var actionStarted = new CountDownLatch(1);
        var block = new Block<String>(1, 1, item -> {
            actionStarted.countDown();
            letTheActionFinish.await();
            throw new ArithmeticException();
        });
        block.onError((item, e) -> { throw new ClassCastException("kill the block"); });
        block.post("poison");
        await(actionStarted);
        block.post("buffered");
        var thrown = new AtomicReference<Throwable>();
        var blockedProducer = Thread.ofVirtual().start(() -> {
            try {
                block.post("parked");
            } catch (Throwable e) {
                thrown.set(e);
            }
        });
        waitFor(() -> block.count() == 3);
        letTheActionFinish.countDown();
        join(blockedProducer);
        assertNotNull(thrown.get());
        assertNotNull(block.failure());
    }

    @Test
    void wait_for_completion_on_a_faulted_block_returns_quietly() throws Exception {
        var block = new Block<String>(item -> { throw new ArithmeticException(); });
        block.onError((item, e) -> { throw new ClassCastException(); });
        block.post("poison");
        waitFor(() -> block.failure() != null);
        assertTrue(block.waitForCompletion(Duration.ofSeconds(5)));
        assertEquals(0, block.count());
    }

    @Test
    void default_error_sink_is_not_compiled_away_in_release_builds() throws Exception {
        var original = System.err;
        var written = new ByteArrayOutputStream();
        System.setErr(new PrintStream(written, true));
        try {
            var processed = new CountDownLatch(1);
            var block = new Block<String>(item -> {
                if (item.equals("poison")) throw new ArithmeticException("visible in production");
                processed.countDown();
            });
            block.post("poison");
            block.post("after");
            await(processed);
            block.waitForCompletion();
            assertTrue(written.toString().contains("ArithmeticException"));
            // The JVM's own: the type of the item and never its value
            assertTrue(written.toString().contains("java.lang.String"));
            assertFalse(written.toString().contains("poison"));
        } finally {
            System.setErr(original);
        }
    }

    // The JVM's own, from here on

    /** An Error an action throws is a failure of its item like any other: the worker lives on. */
    @Test
    void an_error_is_handed_to_the_callback_too() throws Exception {
        var failures = new CopyOnWriteArrayList<Throwable>();
        var processed = new CopyOnWriteArrayList<Integer>();
        var block = new Block<Integer>(item -> {
            if (item == 1) throw new StackOverflowError();
            processed.add(item);
        });
        block.onError((item, e) -> failures.add(e));
        block.post(1);
        block.post(2);
        block.waitForCompletion();
        assertInstanceOf(StackOverflowError.class, failures.getFirst());
        assertEquals(List.of(2), processed);
    }

    @Test
    void what_a_faulted_block_had_queued_is_not_run() throws Exception {
        var gate = new CountDownLatch(1);
        var ran = new CopyOnWriteArrayList<Integer>();
        var block = new Block<Integer>(item -> {
            ran.add(item);
            gate.await();
            throw new ArithmeticException();
        });
        block.onError((item, e) -> { throw new ClassCastException(); });
        for (var i = 0; i < 5; i++) block.post(i);
        gate.countDown();
        waitFor(() -> block.failure() != null);
        block.waitForCompletion();
        assertEquals(List.of(0), ran);
    }
}
