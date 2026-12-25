package net.jasperfx.spikes

import net.jasperfx.marten.testing.PipelineStore
import net.jasperfx.weasel.*

import net.jasperfx.marten.*

import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Q5, builder only, no database: N Marten-shaped operations into a REUSED builder / unit of work. The operations are
 * created once in setup (they are the caller's objects); what is measured is building, paging and composing.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
open class BuilderBenchmark {
    @Param("1", "10", "100")
    var operations = 0

    private lateinit var ops: List<StorageOperation>
    private val builder = CommandBuilder()
    private val cache = CompositeCache()
    private lateinit var uow: UnitOfWork

    @Setup
    fun setup() {
        ops = List(operations) { i ->
            if (i % 2 == 0) UpsertDocument(PipelineStore.TARGET, UUID.randomUUID(), """{"n":$i}""", UUID.randomUUID())
            else UpsertDocument(PipelineStore.USER, UUID.randomUUID(), """{"n":$i}""", UUID.randomUUID())
        }
        uow = UnitOfWork(cache = cache)
    }

    /** The builder alone: write every operation, compose through the shape cache (a hit after the first call). */
    @Benchmark
    fun builderComposeCached(bh: Blackhole) {
        val b = builder
        b.reset()
        for (i in ops.indices) { b.startNewCommand(); ops[i].configureCommand(b) }
        bh.consume(b.compose(cache))
    }

    /** The same without the cache: `StringBuilder.toString()` per unit of work. */
    @Benchmark
    fun builderComposeUncached(bh: Blackhole) {
        val b = builder
        b.reset()
        for (i in ops.indices) { b.startNewCommand(); ops[i].configureCommand(b) }
        bh.consume(b.compose(null))
    }

    /** The whole unit-of-work build: add, page (mark/rewind checks), compose, transaction-control scan, reset. */
    @Benchmark
    fun unitOfWorkBuild(bh: Blackhole) {
        val u = uow
        for (i in ops.indices) u.add(ops[i])
        u.build()
        bh.consume(u.page(0).sql)
        u.reset()
    }
}
