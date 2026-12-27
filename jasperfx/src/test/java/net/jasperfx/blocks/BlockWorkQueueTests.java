package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.await;
import static net.jasperfx.blocks.BlockTesting.join;
import static net.jasperfx.blocks.BlockTesting.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import org.junit.jupiter.api.Test;

/** CoreTests/Blocks/BlockWorkQueueTests.cs (JasperFx v3.38.1; wolverine#6183), by name, and what one posted item wakes on the JVM. */
class BlockWorkQueueTests {
    @Test
    void items_posted_after_the_readers_park_are_all_processed() throws Exception {
        var processed = new AtomicInteger();
        try (var block = new Block<Integer>(4, Block.UNBOUNDED, item -> processed.incrementAndGet())) {
            for (var burst = 1; burst <= 20; burst++) {
                for (var i = 0; i < burst; i++) block.post(i);
                var expected = burst * (burst + 1) / 2;
                waitFor(() -> processed.get() == expected);
                Thread.sleep(5);
            }
            waitFor(() -> block.count() == 0);
        }
    }

    @Test
    void a_slow_item_does_not_hold_up_the_items_behind_it() throws Exception {
        var release = new CountDownLatch(1);
        var slowStarted = new CountDownLatch(1);
        var fastDone = new CountDownLatch(1);
        try (var block = new Block<String>(4, Block.UNBOUNDED, item -> {
            if (item.equals("slow")) {
                slowStarted.countDown();
                release.await();
            } else {
                fastDone.countDown();
            }
        })) {
            block.post("slow");
            await(slowStarted);
            Thread.sleep(50);
            block.post("fast");
            await(fastDone);
            release.countDown();
        }
    }

    @Test
    void an_item_that_waits_on_a_later_item_of_the_same_block_completes() throws Exception {
        var second = new CountDownLatch(1);
        var firstDone = new CountDownLatch(1);
        try (var block = new Block<String>(2, Block.UNBOUNDED, item -> {
            if (item.equals("first")) {
                second.await();
                firstDone.countDown();
            } else {
                second.countDown();
            }
        })) {
            block.post("first");
            Thread.sleep(20);
            block.post("second");
            await(firstDone);
        }
    }

    @Test
    void every_item_from_many_writers_is_processed_once() throws Exception {
        final int writers = 8, perWriter = 20_000;
        var seen = new AtomicIntegerArray(writers * perWriter);
        try (var block = new Block<Integer>(6, Block.UNBOUNDED, seen::incrementAndGet)) {
            var threads = new ArrayList<Thread>();
            for (var w = 0; w < writers; w++) {
                var first = w * perWriter;
                threads.add(Thread.ofVirtual().start(() -> {
                    for (var i = 0; i < perWriter; i++) {
                        block.post(first + i);
                        // Let the workers run dry now and then
                        if (i % 5_000 == 0) sleep(2);
                    }
                }));
            }
            for (var thread : threads) join(thread);
            waitFor(() -> block.count() == 0);
        }
        for (var i = 0; i < seen.length(); i++) assertEquals(1, seen.get(i));
    }

    @Test
    void completing_releases_parked_readers() throws Exception {
        var block = new Block<Integer>(4, Block.UNBOUNDED, item -> { });
        block.post(1);
        waitFor(() -> block.count() == 0);
        Thread.sleep(50);
        assertTrue(block.waitForCompletion(Duration.ofSeconds(10)));
    }

    @Test
    void wait_for_completion_drains_what_the_readers_left() throws Exception {
        var processed = new AtomicInteger();
        var gate = new CountDownLatch(1);
        try (var block = new Block<Integer>(2, Block.UNBOUNDED, item -> {
            gate.await();
            processed.incrementAndGet();
        })) {
            for (var i = 0; i < 10; i++) block.post(i);
            block.complete();
            gate.countDown();
            assertTrue(block.waitForCompletion(Duration.ofSeconds(10)));
            assertEquals(10, processed.get());
            assertEquals(0, block.count());
        }
    }

    // The JVM's own, from here on

    /** wolverine#6183: one posted item wakes one worker, not all ten. Here a worker is a thread that a post starts. */
    @Test
    void one_item_posted_to_an_idle_block_starts_one_worker() throws Exception {
        for (var capacity : new int[] {Block.UNBOUNDED, Block.DEFAULT_BOUNDED_CAPACITY}) {
            var gate = new CountDownLatch(1);
            try (var block = new Block<Integer>(10, capacity, item -> gate.await())) {
                assertEquals(0, block.workers());
                block.post(1);
                assertEquals(1, block.workers());
                block.post(2);
                assertEquals(2, block.workers());
                gate.countDown();
                waitFor(() -> block.workers() == 0);
            }
        }
    }

    @Test
    void no_more_items_run_at_once_than_the_block_has_workers() throws Exception {
        var running = new AtomicInteger();
        var most = new AtomicInteger();
        var block = new Block<Integer>(3, item -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.sleep(1);
            running.decrementAndGet();
        });
        for (var i = 0; i < 100; i++) block.post(i);
        block.waitForCompletion();
        assertEquals(3, most.get());
    }

    @Test
    void one_worker_keeps_the_order_and_sees_what_the_item_before_wrote() throws Exception {
        var seen = new ArrayList<Integer>(); // no lock: each item sees the one before it
        var block = new Block<Integer>(seen::add);
        for (var i = 0; i < 20_000; i++) {
            block.post(i);
            if (i % 1_000 == 0) waitFor(() -> block.count() == 0); // so that several threads take their turn
        }
        block.waitForCompletion();
        for (var i = 0; i < 20_000; i++) assertEquals(i, seen.get(i));
        assertEquals(20_000, seen.size());
    }

    /** .NET drains what is queued one item at a time, on the caller of WaitForCompletionAsync. */
    @Test
    void a_drain_keeps_the_blocks_workers() throws Exception {
        var workers = ConcurrentHashMap.<Thread>newKeySet();
        var allAtOnce = new CountDownLatch(4);
        var gate = new CountDownLatch(1);
        var block = new Block<Integer>(4, item -> {
            if (item < 4) {
                gate.await();
            } else {
                workers.add(Thread.currentThread());
                allAtOnce.countDown();
                await(allAtOnce); // ends only when four of the queued items run at the same time
            }
        });
        var failures = new AtomicInteger();
        block.onError((item, e) -> failures.incrementAndGet());
        for (var i = 0; i < 8; i++) block.post(i);
        block.complete();
        gate.countDown();
        assertTrue(block.waitForCompletion(Duration.ofSeconds(10)));
        assertEquals(0, failures.get());
        assertEquals(4, workers.size());
    }

    /** On .NET two waiters each run what is queued, so a block with one worker runs two items at once. */
    @Test
    void two_threads_that_wait_for_completion_do_not_break_the_order() throws Exception {
        var seen = new ArrayList<Integer>();
        var running = new AtomicInteger();
        var most = new AtomicInteger();
        var block = new Block<Integer>(item -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            Thread.sleep(1);
            seen.add(item);
            running.decrementAndGet();
        });
        for (var i = 0; i < 50; i++) block.post(i);
        var other = Thread.ofVirtual().start(() -> {
            try {
                block.waitForCompletion();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        block.waitForCompletion();
        join(other);
        assertEquals(1, most.get());
        assertEquals(java.util.stream.IntStream.range(0, 50).boxed().toList(), seen);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
