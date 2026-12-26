package net.jasperfx.spikes

import net.jasperfx.blocks.BatchingChannel
import net.jasperfx.blocks.Block
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.time.Duration
import java.util.concurrent.TimeUnit

/*
 * Issue #52: throughput and allocation of the candidates for a block, per item. A publisher posts 10,000 items one
 * after another and waits until the workers have run them all; the score is divided by 10,000. The action only counts
 * the item off, so the number is the price of handing one over. The publishers are virtual threads (jmh.executor), as
 * the callers of the store are; four of them share one candidate in the fourPublishers methods.
 *
 *   ./gradlew :spikes:jmh -Pjmh.includes=BlockBenchmark
 *
 * The .NET side of the same shapes is spikes/dotnet/BlockBaseline. The numbers and what was decided from them:
 * docs/spikes/04-concurrency-primitives/FINDINGS.md.
 */

private const val ITEMS = 10_000

@State(Scope.Thread)
open class Publisher {
    private val work = Work(ITEMS)

    fun run(candidate: Candidate<Work>) {
        val work = work
        work.start()
        repeat(ITEMS) { candidate.post(work) }
        work.await()
    }
}

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(ITEMS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = ["-Djmh.executor=VIRTUAL"])
abstract class BlockShape {
    protected lateinit var candidate: Candidate<Work>

    @TearDown fun stop() = candidate.close()

    @Benchmark @Threads(1) fun onePublisher(publisher: Publisher) = publisher.run(candidate)
    @Benchmark @Threads(4) fun fourPublishers(publisher: Publisher) = publisher.run(candidate)
}

/** One ordered worker: a daemon shard. */
open class OneWorkerBlockBenchmark : BlockShape() {
    @Param("ArrayBlockingQueue", "ArrayBlockingQueue-platform", "LinkedBlockingQueue", "LinkedTransferQueue", "lock", "lock-on-demand",
        "ConcurrentLinkedQueue-park", "JCTools-mpsc", "Disruptor", "coroutine-Channel", "Reactor", "Block")
    lateinit var on: String

    @Setup fun start() { candidate = candidate(on, 1, Work::done) }
}

/** Ten workers: the slices of one page. */
open class TenWorkerBlockBenchmark : BlockShape() {
    @Param("ArrayBlockingQueue", "LinkedBlockingQueue", "LinkedTransferQueue", "lock", "lock-on-demand", "thread-per-item", "coroutine-Channel", "Block")
    lateinit var on: String

    @Setup fun start() { candidate = candidate(on, 10, Work::done) }
}

/**
 * The daemon applies the slices of one page through a block of ten workers that it builds for the page and drains at its
 * end (AggregationRunner). One invocation is one page: build, post 100 slices of `work` tokens of CPU, wait for the last.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = ["-Djmh.executor=VIRTUAL"])
open class PageBlockBenchmark {
    @Param("ArrayBlockingQueue", "lock", "lock-on-demand", "thread-per-item", "coroutine-Channel", "Block") lateinit var on: String
    @Param("0", "2000") var work = 0L

    @Benchmark fun page() {
        val slices = Work(100)
        slices.start()
        candidate<Work>(on, 10) { Blackhole.consumeCPU(work); it.done() }.use { block ->
            repeat(100) { block.post(slices) }
            slices.await()
        }
    }
}

/** Items through jasperfx's BatchingChannel in batches of 100, per item. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(ITEMS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = ["-Djmh.executor=VIRTUAL"])
open class BatchingBlockBenchmark {
    private val batches = Work(ITEMS / 100)
    private lateinit var channel: BatchingChannel<Any>

    @Setup fun start() { channel = BatchingChannel(Duration.ofMillis(250), Block { _: List<Any> -> batches.done() }, 100) }
    @TearDown fun stop() = channel.close()

    @Benchmark fun onePublisher() {
        batches.start()
        repeat(ITEMS) { channel.post(this) }
        batches.await()
    }
}
