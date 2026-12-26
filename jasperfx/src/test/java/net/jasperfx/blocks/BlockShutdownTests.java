package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.await;
import static net.jasperfx.blocks.BlockTesting.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The JVM's own: how a block ends, and what is left of one that nobody ends. */
class BlockShutdownTests {
    @Test
    void complete_alone_works_off_what_was_posted() throws Exception {
        var processed = new AtomicInteger();
        var block = new Block<Integer>(item -> processed.incrementAndGet());
        for (var i = 0; i < 20; i++) block.post(i);
        block.complete();
        block.post(20);
        waitFor(() -> block.count() == 0);
        assertEquals(20, processed.get());
    }

    @Test
    void close_drops_what_is_queued_and_does_not_interrupt_what_runs() throws Exception {
        var started = new CountDownLatch(1);
        var gate = new CountDownLatch(1);
        var finished = new CopyOnWriteArrayList<Integer>();
        var failures = new CopyOnWriteArrayList<Throwable>();
        var block = new Block<Integer>(item -> {
            started.countDown();
            gate.await();
            finished.add(item);
        });
        block.onError((item, e) -> failures.add(e));
        for (var i = 0; i < 5; i++) block.post(i);
        await(started);
        block.close();
        assertEquals(1, block.count());
        gate.countDown();
        assertTrue(block.waitForCompletion(Duration.ofSeconds(10)));
        assertEquals(List.of(0), finished);
        assertTrue(failures.isEmpty());
    }

    @Test
    void a_drain_that_runs_out_of_time_says_so_and_cancel_ends_it() throws Exception {
        var failures = new CopyOnWriteArrayList<Throwable>();
        var block = new Block<Integer>(item -> Thread.sleep(60_000));
        block.onError((item, e) -> failures.add(e));
        block.post(1);
        block.post(2);
        assertFalse(block.waitForCompletion(Duration.ofMillis(50)));
        assertEquals(2, block.count());
        block.cancel();
        assertTrue(block.waitForCompletion(Duration.ofSeconds(10)));
        assertEquals(1, failures.size());
        assertInstanceOf(InterruptedException.class, failures.getFirst());
    }

    @Test
    void an_interrupt_an_action_leaves_behind_is_not_the_next_items() throws Exception {
        var interrupted = new CopyOnWriteArrayList<Boolean>();
        var block = new Block<Integer>(item -> {
            interrupted.add(Thread.currentThread().isInterrupted());
            Thread.currentThread().interrupt();
        });
        for (var i = 0; i < 3; i++) block.post(i);
        block.waitForCompletion();
        assertEquals(List.of(false, false, false), interrupted);
    }

    @Test
    void an_action_that_waits_for_its_own_block_is_refused() throws Exception {
        var failures = new CopyOnWriteArrayList<Throwable>();
        var self = new Block<?>[1];
        var block = new Block<Integer>(item -> self[0].waitForCompletion());
        self[0] = block;
        block.onError((item, e) -> failures.add(e));
        block.post(1);
        waitFor(() -> block.count() == 0);
        assertInstanceOf(IllegalStateException.class, failures.getFirst());
    }

    @Test
    void waiting_for_a_block_that_never_had_an_item_returns_at_once() throws Exception {
        assertTrue(new Block<Integer>(4, item -> { }).waitForCompletion(Duration.ZERO));
    }

    /** An idle block has no thread, so nothing holds on to one that was never closed. */
    @Test
    void a_block_nobody_closed_is_collected() throws Exception {
        var block = usedBlock();
        waitFor(() -> {
            System.gc();
            return block.get() == null;
        });
    }

    private static WeakReference<Block<Integer>> usedBlock() throws InterruptedException {
        var done = new CountDownLatch(3);
        var block = new Block<Integer>(2, item -> done.countDown());
        for (var i = 0; i < 3; i++) block.post(i);
        await(done);
        return new WeakReference<>(block);
    }

    @Test
    void a_block_that_cannot_work_is_refused() {
        assertThrows(IllegalArgumentException.class, () -> new Block<Integer>(0, item -> { }));
        assertThrows(IllegalArgumentException.class, () -> new Block<Integer>(1, 0, item -> { }));
        assertThrows(NullPointerException.class, () -> new Block<Integer>(item -> { }).post(null));
    }
}
