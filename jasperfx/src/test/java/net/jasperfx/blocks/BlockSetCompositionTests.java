package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.await;
import static net.jasperfx.blocks.BlockTesting.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * CoreTests/Blocks/BlockSetCompositionTests.cs (JasperFx v3.38.1), by name: a chain accounts for all of its stages.
 */
class BlockSetCompositionTests {
    @Test
    void count_reflects_downstream_backlog() throws Exception {
        var gate = new CountDownLatch(1);
        var processed = new AtomicInteger();
        var downstream = new Block<String>(item -> {
            gate.await();
            processed.incrementAndGet();
        });
        try (var set = downstream.<Integer>pushUpstream(String::valueOf)) {
            for (var i = 0; i < 10; i++) set.post(i);
            waitFor(() -> downstream.count() == 10);
            waitFor(() -> set.count() == 10);
            gate.countDown();
            waitFor(() -> set.count() == 0);
            assertEquals(10, processed.get());
        }
    }

    @Test
    void count_does_not_double_count_the_top_stage() throws Exception {
        var gate = new CountDownLatch(1);
        var downstream = new Block<String>(item -> { });
        try (var set = downstream.<Integer>pushUpstream(i -> {
            gate.await();
            return i.toString();
        })) {
            for (var i = 0; i < 10; i++) set.post(i);
            assertEquals(10, set.count());
            gate.countDown();
            waitFor(() -> set.count() == 0);
        }
    }

    @Test
    void wait_for_completion_drains_the_downstream_block_too() throws Exception {
        var processed = new AtomicInteger();
        var downstream = new Block<String>(item -> {
            Thread.sleep(10);
            processed.incrementAndGet();
        });
        var set = downstream.<Integer>pushUpstream(String::valueOf);
        for (var i = 0; i < 10; i++) set.post(i);
        set.waitForCompletion();
        assertEquals(10, processed.get());
    }

    // The JVM's own, from here on

    /** Three stages, the middle one a batch: what the daemon's page pipeline and an outgoing message queue look like. */
    @Test
    void a_chain_of_three_stages_keeps_the_order_and_drains_whole() throws Exception {
        var batches = new CopyOnWriteArrayList<List<String>>();
        var last = new Block<List<String>>(batches::add);
        var chain = new BatchingChannel<>(Duration.ofMinutes(10), last, 4).<Integer>pushUpstream(i -> i % 2 == 0 ? "#" + i : null);
        for (var i = 0; i < 20; i++) chain.post(i);
        assertTrue(chain.waitForCompletion(Duration.ofSeconds(10)));
        assertEquals(List.of(List.of("#0", "#2", "#4", "#6"), List.of("#8", "#10", "#12", "#14"), List.of("#16", "#18")), batches);
        assertEquals(0, chain.count());
    }

    @Test
    void a_full_stage_holds_up_the_ones_before_it_and_the_publisher() throws Exception {
        var gate = new CountDownLatch(1);
        var processed = new AtomicInteger();
        var transformed = new AtomicInteger();
        var last = new Block<Integer>(1, 2, item -> {
            gate.await();
            processed.incrementAndGet();
        });
        var chain = last.<Integer>pushUpstream(i -> {
            transformed.incrementAndGet();
            return i;
        });
        for (var i = 0; i < 20; i++) chain.post(i);
        waitFor(() -> transformed.get() == 4); // one running, two queued, one waiting for room
        Thread.sleep(50);
        assertEquals(4, transformed.get());
        gate.countDown();
        chain.waitForCompletion();
        assertEquals(20, processed.get());
    }

    @Test
    void a_timeout_is_one_for_the_whole_chain_and_cancel_ends_every_stage() throws Exception {
        var interrupted = new CountDownLatch(1);
        var last = new Block<Integer>(item -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        });
        var chain = last.<Integer>pushUpstream(i -> i);
        for (var i = 0; i < 3; i++) chain.post(i);
        assertFalse(chain.waitForCompletion(Duration.ofMillis(100)));
        chain.cancel();
        await(interrupted);
        assertTrue(chain.waitForCompletion(Duration.ofSeconds(10)));
        assertEquals(0, chain.count());
    }
}
