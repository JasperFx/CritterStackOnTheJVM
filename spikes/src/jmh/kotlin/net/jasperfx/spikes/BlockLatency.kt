package net.jasperfx.spikes

import net.jasperfx.blocks.BatchingChannel
import net.jasperfx.blocks.Block
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/*
 * Issue #52: what one item costs a block whose workers are idle. An item is posted every millisecond, long after
 * the workers parked, and says when it was posted: `post` is how long the publisher was held, `start` how long the item
 * waited for a worker. A plain main and not JMH, because every sample needs its workers parked. The .NET side
 * (spikes/dotnet/BlockBaseline, `latency`) is the same loop, its publisher on the thread pool as this one is on a carrier.
 *
 *   java -cp spikes/build/libs/spikes-jmh.jar net.jasperfx.spikes.BlockLatencyKt [samples] [candidate...]
 */

private class Sample { @Volatile var posted = 0L; @Volatile var started = 0L; var held = 0L }

fun main(args: Array<String>) {
    val samples = args.firstOrNull()?.toInt() ?: 3_000
    val names = args.drop(1).ifEmpty {
        listOf("ArrayBlockingQueue", "ArrayBlockingQueue-platform", "LinkedTransferQueue", "lock", "lock-on-demand", "ConcurrentLinkedQueue-park",
            "thread-per-item", "JCTools-mpsc", "Disruptor", "coroutine-Channel", "Reactor", "Block")
    }
    println("| Built on | Workers | post p50 | post p99 | start p50 | start p99 |")
    println("|---|---:|---:|---:|---:|---:|")
    for (workers in listOf(1, 10)) for (name in names) {
        if (workers > 1 && name in setOf("ConcurrentLinkedQueue-park", "JCTools-mpsc", "Disruptor", "Reactor")) continue
        // The publisher is a virtual thread, as the callers of the store are
        Thread.ofVirtual().start { println(row(name, workers, samples)) }.join()
    }
    if (args.size < 2) println("\nA batch of one item with a timeout of 50 ms arrives after: ${batchTimeouts()}")
}

private fun batchTimeouts(): String {
    val arrived = LinkedBlockingQueue<Long>()
    BatchingChannel(Duration.ofMillis(50), Block { _: List<String> -> arrived.put(System.nanoTime()) }, 100).use { channel ->
        val waits = List(60) { val posted = System.nanoTime(); channel.post("item"); (arrived.take() - posted) / 1e6 }.drop(10).sorted()
        return "p50 %.2f ms, longest %.2f ms".format(waits[waits.size / 2], waits.last())
    }
}

private fun row(name: String, workers: Int, samples: Int): String {
    val done = AtomicInteger()
    val taken = List(samples * 2) { Sample() } // the first half warms up
    candidate<Sample>(name, workers) { it.started = System.nanoTime(); done.incrementAndGet() }.use { candidate ->
        for ((i, sample) in taken.withIndex()) {
            do LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1)) while (done.get() < i)
            sample.posted = System.nanoTime()
            candidate.post(sample)
            sample.held = System.nanoTime() - sample.posted
        }
        while (done.get() < taken.size) LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
    }
    val measured = taken.drop(samples)
    val post = measured.map { it.held }.sorted()
    val start = measured.map { it.started - it.posted }.sorted()
    fun micros(sorted: List<Long>, percentile: Double) = "%.1f us".format(sorted[((sorted.size - 1) * percentile).toInt()] / 1000.0)
    return "| $name | $workers | ${micros(post, .5)} | ${micros(post, .99)} | ${micros(start, .5)} | ${micros(start, .99)} |"
}
