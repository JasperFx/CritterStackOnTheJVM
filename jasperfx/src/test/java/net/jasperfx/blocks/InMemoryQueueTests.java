package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.join;
import static net.jasperfx.blocks.BlockTesting.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** CoreTests/Blocks/InMemoryQueueTests.cs (JasperFx v3.38.1), by name, with shorter pauses. */
class InMemoryQueueTests {
    private static List<UUID> randomList() {
        return Stream.generate(UUID::randomUUID).limit(100).toList();
    }

    private static void publishInParallel(Block<UUID> queue, List<List<UUID>> lists) throws InterruptedException {
        var writers = lists.stream().map(list -> Thread.ofVirtual().start(() -> list.forEach(queue::post))).toList();
        for (var writer : writers) join(writer);
    }

    @Test
    void process_a_bunch() throws Exception {
        var list = new ArrayList<UUID>();
        var expected = randomList();
        try (var queue = new Block<UUID>(n -> {
            Thread.sleep(ThreadLocalRandom.current().nextInt(1, 5));
            list.add(n);
        })) {
            expected.forEach(queue::post);
            queue.waitForCompletion();
        }
        assertEquals(expected, list);
    }

    @Test
    void process_with_parallel_writers() throws Exception {
        var expected = List.of(randomList(), randomList(), randomList(), randomList());
        var list = new ArrayList<UUID>();
        try (var queue = new Block<UUID>(n -> {
            Thread.sleep(1);
            list.add(n);
        })) {
            publishInParallel(queue, expected);
            queue.waitForCompletion();
        }
        assertEquals(expected.stream().flatMap(List::stream).sorted().toList(), list.stream().sorted().toList());
    }

    @Test
    void process_with_parallel_writers_and_parallel_readers() throws Exception {
        var expected = List.of(randomList(), randomList(), randomList(), randomList());
        var list = new ConcurrentLinkedQueue<UUID>();
        try (var queue = new Block<UUID>(10, n -> {
            Thread.sleep(ThreadLocalRandom.current().nextInt(1, 5));
            list.add(n);
        })) {
            publishInParallel(queue, expected);
            queue.waitForCompletion();
        }
        assertEquals(expected.stream().flatMap(List::stream).sorted().toList(), list.stream().sorted().toList());
    }

    @Test
    void synchronous_Post_does_not_drop_items_when_the_bounded_channel_fills() throws Exception {
        final int count = 25_000;
        var processed = new AtomicInteger();
        var gate = new CountDownLatch(1);
        try (var queue = new Block<Integer>(1, Block.DEFAULT_BOUNDED_CAPACITY, item -> {
            gate.await();
            processed.incrementAndGet();
        })) {
            var producer = Thread.ofVirtual().start(() -> {
                for (var i = 0; i < count; i++) queue.post(i);
            });
            // One running, the block full, and the producer waiting inside its post
            waitFor(() -> queue.count() == Block.DEFAULT_BOUNDED_CAPACITY + 2);
            assertTrue(producer.isAlive());
            gate.countDown();
            join(producer);
            queue.waitForCompletion();
        }
        assertEquals(count, processed.get());
    }

    @Test
    void unbounded_block_never_blocks_or_drops_on_Post() throws Exception {
        final int count = 25_000;
        var processed = new AtomicInteger();
        var gate = new CountDownLatch(1);
        try (var queue = new Block<Integer>(1, Block.UNBOUNDED, item -> {
            gate.await();
            processed.incrementAndGet();
        })) {
            for (var i = 0; i < count; i++) queue.post(i);
            assertEquals(count, queue.count());
            gate.countDown();
            queue.waitForCompletion();
        }
        assertEquals(count, processed.get());
    }
}
