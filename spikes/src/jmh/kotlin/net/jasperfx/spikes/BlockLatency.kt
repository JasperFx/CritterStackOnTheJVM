package net.jasperfx.spikes

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/*
 * Issue #52: what one item costs a block whose workers are idle. An item is posted every 300 microseconds, long after
 * the workers parked, and says when it was posted: `post` is how long the publisher was held, `start` how long the item
 * waited for a worker. A plain main and not JMH, because every sample needs its workers parked. The .NET side
 * (spikes/dotnet/BlockBaseline, `latency`) is the same loop.
 *
 *   java -cp spikes/build/libs/spikes-jmh.jar net.jasperfx.spikes.BlockLatencyKt [samples] [candidate...]
 */

private class Sample { @Volatile var posted = 0L; @Volatile var started = 0L; var held = 0L }

fun main(args: Array<String>) {
    val samples = args.firstOrNull()?.toInt() ?: 5_000
    val names = args.drop(1).ifEmpty {
        listOf("ArrayBlockingQueue", "ArrayBlockingQueue-platform", "LinkedTransferQueue", "lock", "lock-on-demand", "ConcurrentLinkedQueue-park",
            "thread-per-item", "JCTools-mpsc", "Disruptor", "coroutine-Channel", "Reactor")
    }
    println("| Built on | Workers | post p50 | post p99 | start p50 | start p99 |")
    println("|---|---:|---:|---:|---:|---:|")
    for (workers in listOf(1, 10)) for (name in names) {
        if (workers > 1 && name in setOf("ConcurrentLinkedQueue-park", "JCTools-mpsc", "Disruptor", "Reactor")) continue
        // The publisher is a virtual thread, as the callers of the store are
        Thread.ofVirtual().start { println(row(name, workers, samples)) }.join()
    }
}

private fun row(name: String, workers: Int, samples: Int): String {
    val done = AtomicInteger()
    val taken = List(samples * 2) { Sample() } // the first half warms up
    candidate<Sample>(name, workers) { it.started = System.nanoTime(); done.incrementAndGet() }.use { candidate ->
        for ((i, sample) in taken.withIndex()) {
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(300))
            sample.posted = System.nanoTime()
            candidate.post(sample)
            sample.held = System.nanoTime() - sample.posted
            while (done.get() <= i) LockSupport.parkNanos(20_000)
        }
    }
    val measured = taken.drop(samples)
    val post = measured.map { it.held }.sorted()
    val start = measured.map { it.started - it.posted }.sorted()
    fun micros(sorted: List<Long>, percentile: Double) = "%.1f µs".format(sorted[((sorted.size - 1) * percentile).toInt()] / 1000.0)
    return "| $name | $workers | ${micros(post, .5)} | ${micros(post, .99)} | ${micros(start, .5)} | ${micros(start, .99)} |"
}
