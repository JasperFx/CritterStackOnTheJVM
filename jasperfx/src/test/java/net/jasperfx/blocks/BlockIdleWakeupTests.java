package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** CoreTests/Blocks/BlockIdleWakeupTests.cs (JasperFx v3.38.1; wolverine#4167), by name: a post never runs the action itself. */
class BlockIdleWakeupTests {
    private static void assertFullyDrained(Block<?> block) throws InterruptedException {
        assertTrue(block.waitForCompletion(Duration.ofSeconds(5)));
        assertEquals(0, block.count());
    }

    @Test
    void post_after_idle_does_not_process_inline_on_the_publisher() throws Exception {
        var publisher = Thread.currentThread();
        var processed = new AtomicInteger();
        var inline = new AtomicInteger();
        var firstDone = new CountDownLatch(1);
        var secondDone = new CountDownLatch(1);
        try (var block = new Block<String>(5, Block.UNBOUNDED, item -> {
            if (Thread.currentThread() == publisher) inline.incrementAndGet();
            processed.incrementAndGet();
            (item.equals("first") ? firstDone : secondDone).countDown();
        })) {
            block.post("first");
            await(firstDone);
            Thread.sleep(100);
            block.post("second");
            assertEquals(0, inline.get());
            await(secondDone);
            assertEquals(2, processed.get());
            assertFullyDrained(block);
        }
    }

    @Test
    void burst_posted_after_idle_is_fully_drained() throws Exception {
        final int wave = 20;
        var processed = new AtomicInteger();
        var idle = new CountDownLatch(1);
        var done = new CountDownLatch(1 + wave);
        try (var block = new Block<Integer>(5, Block.UNBOUNDED, item -> {
            processed.incrementAndGet();
            idle.countDown();
            done.countDown();
        })) {
            block.post(0);
            await(idle);
            Thread.sleep(100);
            for (var i = 1; i <= wave; i++) block.post(i);
            await(done);
            assertEquals(1 + wave, processed.get());
            assertFullyDrained(block);
        }
    }

    /** The publisher is a virtual thread too, as the callers of the store are: it must not lend itself to the action either. */
    @ParameterizedTest
    @ValueSource(ints = {Block.UNBOUNDED, Block.DEFAULT_BOUNDED_CAPACITY})
    void a_burst_posted_after_idle_never_executes_on_the_publisher(int capacity) throws Exception {
        final int wave = 20;
        var inline = new AtomicInteger();
        var publisher = new Thread[1];
        var idle = new CountDownLatch(1);
        var done = new CountDownLatch(1 + wave);
        try (var block = new Block<Integer>(5, capacity, item -> {
            if (Thread.currentThread() == publisher[0]) inline.incrementAndGet();
            idle.countDown();
            done.countDown();
        })) {
            publisher[0] = Thread.ofVirtual().unstarted(() -> {
                block.post(0);
                try {
                    await(idle);
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
                for (var i = 1; i <= wave; i++) block.post(i);
            });
            publisher[0].start();
            await(done);
            assertEquals(0, inline.get());
            assertFullyDrained(block);
        }
    }

    @Test
    void post_does_not_absorb_the_latency_of_a_slow_action() throws Exception {
        var firstDone = new CountDownLatch(1);
        var slowDone = new CountDownLatch(1);
        try (var block = new Block<String>(5, Block.UNBOUNDED, item -> {
            if (item.equals("first")) {
                firstDone.countDown();
                return;
            }
            Thread.sleep(750);
            slowDone.countDown();
        })) {
            block.post("first");
            await(firstDone);
            Thread.sleep(100);
            var start = System.nanoTime();
            block.post("slow");
            var held = Duration.ofNanos(System.nanoTime() - start);
            assertTrue(held.toMillis() < 250, "the post took " + held);
            await(slowDone);
        }
    }
}
