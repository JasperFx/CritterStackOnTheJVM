package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** CoreTests/Blocks/BatchingChannelTests.cs (JasperFx v3.38.1), by name. */
class BatchingChannelTests {
    /** A channel over a block that keeps every batch. */
    private static final class Capture {
        final List<List<Integer>> batches = new CopyOnWriteArrayList<>();
        final CountDownLatch firstBatch = new CountDownLatch(1);
        final BatchingChannel<Integer> channel;

        Capture(Duration timeout, int batchSize) {
            channel = new BatchingChannel<>(timeout, new Block<>(batch -> {
                batches.add(batch);
                firstBatch.countDown();
            }), batchSize);
        }

        List<Integer> items() {
            return batches.stream().flatMap(List::stream).toList();
        }

        void assertFirstBatchWithin(Duration time, String message) throws InterruptedException {
            assertTrue(firstBatch.await(time.toMillis(), TimeUnit.MILLISECONDS), message);
        }
    }

    private static List<Integer> range(int count) {
        return IntStream.range(0, count).boxed().toList();
    }

    @Test
    void steady_trickle_faster_than_the_timeout_still_flushes_within_the_max_age() throws Exception {
        var capture = new Capture(Duration.ofMillis(250), 100);
        var posted = new AtomicInteger();
        var posting = Thread.ofVirtual().start(() -> {
            for (var i = 0; i < 20; i++) {
                capture.channel.post(i);
                posted.incrementAndGet();
                try {
                    Thread.sleep(25);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        capture.assertFirstBatchWithin(Duration.ofSeconds(2), "the first batch should flush within the max age though items keep coming");
        assertTrue(posted.get() < 20, "the first batch waited for the trickle to stop");
        posting.join();
        capture.channel.waitForCompletion();
        assertEquals(range(20), capture.items());
    }

    @Test
    void the_trailing_batch_is_delivered_exactly_once_when_completion_races_the_timer() throws Exception {
        for (var attempt = 0; attempt < 50; attempt++) {
            var capture = new Capture(Duration.ofMillis(20), 100);
            for (var i = 0; i < 5; i++) capture.channel.post(i);
            Thread.sleep(20);
            capture.channel.waitForCompletion();
            assertEquals(range(5), capture.items(), "attempt " + attempt);
        }
    }

    @Test
    void lone_item_flushes_after_the_timeout() throws Exception {
        var capture = new Capture(Duration.ofMillis(100), 100);
        var start = System.nanoTime();
        capture.channel.post(42);
        capture.assertFirstBatchWithin(Duration.ofSeconds(2), "the lone item never came");
        assertTrue(System.nanoTime() - start >= 100_000_000, "the batch did not wait for its timeout");
        capture.channel.waitForCompletion();
        assertEquals(List.of(42), capture.items());
    }

    @Test
    void reaching_the_batch_size_flushes_immediately() throws Exception {
        var capture = new Capture(Duration.ofMinutes(10), 10);
        for (var i = 0; i < 10; i++) capture.channel.post(i);
        capture.assertFirstBatchWithin(Duration.ofSeconds(2), "a full batch should flush without waiting on the timer");
        capture.channel.waitForCompletion();
        assertEquals(List.of(range(10)), capture.batches);
    }

    @Test
    void trigger_batch_right_after_post_flushes_without_waiting_for_the_timeout() throws Exception {
        for (var i = 0; i < 10; i++) {
            var capture = new Capture(Duration.ofSeconds(30), 100);
            capture.channel.post(i);
            capture.channel.triggerBatch();
            capture.assertFirstBatchWithin(Duration.ofSeconds(2), "triggerBatch must cover the item posted before it");
            assertEquals(List.of(List.of(i)), capture.batches);
            capture.channel.complete();
        }
    }

    @Test
    void trigger_batch_covers_every_item_posted_before_it_in_one_batch() throws Exception {
        var capture = new Capture(Duration.ofSeconds(30), 100);
        for (var i = 1; i <= 3; i++) capture.channel.post(i);
        capture.channel.triggerBatch();
        capture.assertFirstBatchWithin(Duration.ofSeconds(2), "no batch");
        Thread.sleep(100);
        assertEquals(List.of(List.of(1, 2, 3)), capture.batches);
        capture.channel.complete();
    }

    @Test
    void an_item_posted_after_trigger_batch_keeps_its_own_batch_and_timer() throws Exception {
        var capture = new Capture(Duration.ofSeconds(30), 100);
        capture.channel.post(1);
        capture.channel.triggerBatch();
        capture.channel.post(2); // at once: .NET's test waits for the first batch here
        capture.assertFirstBatchWithin(Duration.ofSeconds(2), "no batch");
        Thread.sleep(300);
        assertEquals(List.of(List.of(1)), capture.batches);
        capture.channel.triggerBatch();
        waitFor(() -> capture.batches.size() == 2);
        assertEquals(List.of(List.of(1), List.of(2)), capture.batches);
        capture.channel.complete();
    }

    @Test
    void trigger_batch_on_an_idle_channel_leaves_the_next_item_to_its_timer() throws Exception {
        var capture = new Capture(Duration.ofMillis(300), 100);
        capture.channel.triggerBatch();
        var start = System.nanoTime();
        capture.channel.post(1);
        capture.assertFirstBatchWithin(Duration.ofSeconds(5), "no batch");
        assertTrue(System.nanoTime() - start >= 300_000_000);
        assertEquals(List.of(List.of(1)), capture.batches);
        capture.channel.complete();
    }

    // The JVM's own, from here on

    @Test
    void items_from_many_writers_arrive_once_in_batches_no_larger_than_asked_for() throws Exception {
        var capture = new Capture(Duration.ofMillis(5), 64);
        var writers = IntStream.range(0, 8).mapToObj(w -> Thread.ofVirtual().start(() -> {
            for (var i = 0; i < 5_000; i++) capture.channel.post(w * 5_000 + i);
        })).toList();
        for (var writer : writers) writer.join();
        capture.channel.waitForCompletion();
        assertEquals(range(40_000), capture.items().stream().sorted().toList());
        assertTrue(capture.batches.stream().allMatch(batch -> batch.size() <= 64));
        assertEquals(0, capture.channel.count());
    }

    /** .NET holds the channel's lock while it waits for the block behind, so there a trigger waits too. */
    @Test
    void a_full_block_behind_holds_up_the_publisher_but_not_a_trigger() throws Exception {
        var gate = new CountDownLatch(1);
        var received = new AtomicInteger();
        var channel = new BatchingChannel<Integer>(Duration.ofMillis(5), new Block<>(1, 1, batch -> {
            gate.await();
            received.addAndGet(batch.size());
        }), 1_000);
        var total = Block.DEFAULT_BOUNDED_CAPACITY + 5_000;
        var publisher = Thread.ofVirtual().start(() -> {
            for (var i = 0; i < total; i++) channel.post(i);
        });
        // A batch running, one queued, one on its way, the channel full and a post waiting
        waitFor(() -> channel.count() >= Block.DEFAULT_BOUNDED_CAPACITY + 1);
        assertTrue(publisher.isAlive());
        channel.triggerBatch();
        gate.countDown();
        publisher.join();
        channel.waitForCompletion();
        assertEquals(total, received.get());
    }

    @Test
    void items_the_block_behind_did_not_take_are_told_to_the_callback() throws Exception {
        var behind = new Block<List<Integer>>(batch -> { throw new ArithmeticException(); });
        behind.onError((batch, e) -> { throw new ClassCastException(); });
        var failures = new CopyOnWriteArrayList<Throwable>();
        var channel = new BatchingChannel<>(Duration.ofMinutes(1), behind, 2);
        channel.onError((item, e) -> failures.add(e));
        channel.post(1);
        channel.post(2);
        waitFor(() -> behind.failure() != null);
        channel.post(3);
        channel.post(4);
        waitFor(() -> failures.size() == 2);
        assertInstanceOf(IllegalStateException.class, failures.getFirst());
        channel.onError((item, e) -> { throw new ClassCastException(); });
        channel.post(5);
        channel.triggerBatch();
        waitFor(() -> channel.count() == 0);
        assertThrows(IllegalStateException.class, () -> channel.post(6));
        channel.waitForCompletion();
    }

    @Test
    void close_drops_the_batch_that_was_not_due() throws Exception {
        var capture = new Capture(Duration.ofMinutes(10), 100);
        capture.channel.post(1);
        capture.channel.close();
        assertTrue(capture.channel.waitForCompletion(Duration.ofSeconds(10)));
        assertTrue(capture.batches.isEmpty());
    }

    /** A timeout longer than a long of nanoseconds, which Duration.toNanos refuses. */
    @Test
    void a_channel_may_have_no_timeout_to_speak_of() throws Exception {
        var capture = new Capture(Duration.ofSeconds(Long.MAX_VALUE), 2);
        capture.channel.post(0);
        capture.channel.post(1);
        capture.assertFirstBatchWithin(Duration.ofSeconds(2), "no batch");
        capture.channel.waitForCompletion();
        assertEquals(List.of(range(2)), capture.batches);
    }
}
