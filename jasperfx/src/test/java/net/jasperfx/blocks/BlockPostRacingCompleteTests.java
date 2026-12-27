package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.await;
import static net.jasperfx.blocks.BlockTesting.join;
import static net.jasperfx.blocks.BlockTesting.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** CoreTests/Blocks/BlockPostRacingCompleteTests.cs (JasperFx v3.38.1; jasperfx#1231), by name. A post is one call here, so its two are one. */
class BlockPostRacingCompleteTests {
    /** Capacity one and an action held on a gate: "a" is in the action, "b" fills the block, so the next post waits. */
    private static final class FullBlock implements AutoCloseable {
        final CountDownLatch gate = new CountDownLatch(1);
        final List<String> processed = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final Block<String> block;
        final Thread waiting;

        FullBlock() throws InterruptedException {
            var started = new CountDownLatch(1);
            block = new Block<>(1, 1, item -> {
                started.countDown();
                gate.await();
                processed.add(item);
            });
            block.onError((item, e) -> errors.add(e));
            block.post("a");
            await(started);
            block.post("b");
            waiting = Thread.ofVirtual().start(() -> {
                try {
                    block.post("c");
                } catch (Throwable e) {
                    thrown.set(e);
                }
            });
            waitFor(() -> block.count() == 3);
        }

        @Override public void close() {
            gate.countDown();
            block.close();
        }
    }

    @Test
    void a_sync_post_waiting_for_room_when_the_block_completes_is_dropped_without_an_error() throws Exception {
        try (var full = new FullBlock()) {
            full.block.complete();
            join(full.waiting);
            assertNull(full.thrown.get());
            full.gate.countDown();
            assertTrue(full.block.waitForCompletion(Duration.ofSeconds(10)));
            assertEquals(List.of("a", "b"), full.processed);
            assertTrue(full.errors.isEmpty());
        }
    }

    @Test
    void a_post_waiting_for_room_when_the_block_faults_still_sees_the_fault() throws Exception {
        var gate = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var block = new Block<String>(1, 1, item -> {
            started.countDown();
            gate.await();
            throw new ArithmeticException();
        });
        block.onError((item, e) -> { throw new IllegalStateException("broken error handling"); });
        block.post("a");
        await(started);
        block.post("b");
        var thrown = new AtomicReference<Throwable>();
        var post = Thread.ofVirtual().start(() -> {
            try {
                block.post("c");
            } catch (Throwable e) {
                thrown.set(e);
            }
        });
        waitFor(() -> block.count() == 3);
        gate.countDown();
        join(post);
        assertInstanceOf(IllegalStateException.class, thrown.get());
        assertNotNull(block.failure());
        assertSame(block.failure(), thrown.get().getCause());
    }

    // The JVM's own, from here on

    @Test
    void a_post_waiting_for_room_when_the_block_is_closed_is_dropped_with_what_was_queued() throws Exception {
        try (var full = new FullBlock()) {
            full.block.close();
            join(full.waiting);
            assertNull(full.thrown.get());
            assertEquals(1, full.block.count()); // "a", which is running
            full.gate.countDown();
            assertTrue(full.block.waitForCompletion(Duration.ofSeconds(10)));
            assertEquals(List.of("a"), full.processed);
        }
    }

    @Test
    void a_post_interrupted_while_it_waits_for_room_is_not_posted_and_keeps_its_interrupt() throws Exception {
        try (var full = new FullBlock()) {
            var interrupted = new boolean[1];
            var thrown = new AtomicReference<Throwable>();
            var post = Thread.ofVirtual().start(() -> {
                try {
                    full.block.post("d");
                } catch (Throwable e) {
                    thrown.set(e);
                    interrupted[0] = Thread.currentThread().isInterrupted();
                }
            });
            waitFor(() -> full.block.count() == 4);
            post.interrupt();
            join(post);
            assertInstanceOf(CancellationException.class, thrown.get());
            assertTrue(interrupted[0]);
            assertEquals(3, full.block.count());
            full.gate.countDown();
            join(full.waiting);
            full.block.waitForCompletion();
            assertEquals(List.of("a", "b", "c"), full.processed);
        }
    }
}
