package net.jasperfx.blocks;

import static org.junit.jupiter.api.Assertions.fail;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Waits that fail a test instead of hanging it. */
final class BlockTesting {
    private BlockTesting() {
    }

    static void await(CountDownLatch latch) throws InterruptedException {
        if (!latch.await(10, TimeUnit.SECONDS)) fail("It did not happen in time");
    }

    static void waitFor(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("The block did not get there in time");
            Thread.sleep(1);
        }
    }

    static void join(Thread thread) throws InterruptedException {
        if (!thread.join(java.time.Duration.ofSeconds(10))) fail("The thread did not end in time");
    }
}
