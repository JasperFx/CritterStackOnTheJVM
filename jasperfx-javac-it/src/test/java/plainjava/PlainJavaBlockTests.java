package plainjava;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import net.jasperfx.blocks.BatchingChannel;
import net.jasperfx.blocks.Block;
import net.jasperfx.blocks.BlockBase;
import net.jasperfx.blocks.ConditionalWaiter;
import net.jasperfx.blocks.RetryBlock;
import net.jasperfx.blocks.WatchedObservable;
import org.junit.jupiter.api.Test;

/** The blocks of issue #52 from an application written in Java: javac alone, no Kotlin on the classpath. */
class PlainJavaBlockTests {
    record Page(int floor, int ceiling) { }

    sealed interface ShardEvent { }
    record Advanced(long sequence) implements ShardEvent { }
    record Stopped(String reason) implements ShardEvent { }

    @Test
    void one_worker_runs_pages_in_order_and_drains() throws Exception {
        var applied = new ArrayList<Page>();
        try (var block = new Block<Page>(applied::add)) {
            block.onError((page, failure) -> { throw new AssertionError(failure); });
            for (var i = 0; i < 100; i++) block.post(new Page(i * 10, i * 10 + 10));
            assertTrue(block.waitForCompletion(Duration.ofSeconds(10)));
        }
        assertEquals(100, applied.size());
        assertEquals(new Page(990, 1000), applied.getLast());
    }

    /** The daemon's shape: load a page, group it, apply it, with room for two pages between the stages. */
    @Test
    void stages_are_chained_in_front_of_a_block() throws Exception {
        var totals = new ArrayList<Integer>();
        var apply = new Block<List<Integer>>(1, 2, group -> totals.add(group.stream().mapToInt(Integer::intValue).sum()));
        try (BlockBase<Page> pages = apply.pushUpstream(4, page -> List.of(page.floor(), page.ceiling()))) {
            for (var i = 0; i < 10; i++) pages.post(new Page(i, i + 1));
            pages.waitForCompletion();
        }
        assertEquals(100, totals.stream().mapToInt(Integer::intValue).sum());
    }

    @Test
    void items_are_gathered_into_batches() throws Exception {
        var sizes = new ConcurrentLinkedQueue<Integer>();
        try (var channel = new BatchingChannel<String>(Duration.ofMillis(250), new Block<>(batch -> sizes.add(batch.size())), 3)) {
            for (var i = 0; i < 7; i++) channel.post("message " + i);
            channel.triggerBatch();
            channel.waitForCompletion();
        }
        assertEquals(List.of(3, 3, 1), List.copyOf(sizes));
    }

    @Test
    void a_failed_item_is_retried_while_the_block_drains() throws Exception {
        var attempts = new AtomicInteger();
        try (var retries = new RetryBlock<String>(message -> {
            if (attempts.incrementAndGet() < 3) throw new java.io.IOException("not yet"); // a checked exception is fine
        }, System.getLogger("plainjava")).pauses(Duration.ofMillis(1)).maximumAttempts(5).shouldRetry(e -> e instanceof java.io.IOException)) {
            retries.post("a dead letter");
            retries.drain();
        }
        assertEquals(3, attempts.get());
    }

    @Test
    void a_state_is_waited_for() throws Exception {
        try (var tracker = new WatchedObservable<ShardEvent>(System.getLogger("plainjava"))) {
            var waiter = new ConditionalWaiter<>(Advanced.class, event -> event.sequence() >= 10, tracker, Duration.ofSeconds(10));
            for (var i = 0L; i < 20; i++) tracker.publish(new Advanced(i));
            assertEquals(10, waiter.await().sequence());
        }
    }
}
