package net.jasperfx.blocks;

import static net.jasperfx.blocks.BlockTesting.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** CoreTests/Blocks/BlockBoundedDrainCountTests.cs (JasperFx v3.38.1; jasperfx#1400), by name. */
class BlockBoundedDrainCountTests {
    @Test
    void count_is_zero_after_the_leftovers_of_a_completed_bounded_block_run() throws Exception {
        var processed = new AtomicInteger();
        var started = new CountDownLatch(1);
        var gate = new CountDownLatch(1);
        try (var block = new Block<Integer>(1, 100, item -> {
            started.countDown();
            gate.await();
            processed.incrementAndGet();
        })) {
            block.post(0);
            await(started);
            for (var i = 1; i <= 3; i++) block.post(i);
            block.complete();
            gate.countDown();
            assertTrue(block.waitForCompletion(Duration.ofSeconds(10)));
            assertEquals(4, processed.get());
            assertEquals(0, block.count());
        }
    }
}
