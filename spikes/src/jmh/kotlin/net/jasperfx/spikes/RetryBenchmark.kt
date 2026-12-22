package net.jasperfx.spikes

import net.jasperfx.weasel.*

import net.jasperfx.marten.*

import io.github.resilience4j.retry.Retry
import io.github.resilience4j.retry.RetryConfig
import org.openjdk.jmh.annotations.*
import org.openjdk.jmh.infra.Blackhole
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/**
 * Q5, retry overhead on the SUCCESS path, no-op body. The body returns a field of the state object, so a capturing
 * lambda captures `this` (the realistic shape: callers pass their unit of work).
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
open class RetryBenchmark {
    @JvmField var value = 42L
    private val policy = RetryPolicy()
    private val ctx = AttemptContext()
    private val r4j: Retry = Retry.of("bench", RetryConfig.custom<Any>().maxAttempts(4).waitDuration(Duration.ofMillis(50)).build())
    private val spring = org.springframework.core.retry.RetryTemplate(
        org.springframework.core.retry.RetryPolicy.builder().maxRetries(3).delay(Duration.ofMillis(50)).build())

    companion object {
        /** Non-capturing: a singleton, the Polly static-lambda equivalent. */
        @JvmStatic val READ: Retries.Attempt<RetryBenchmark, Long> = Retries.Attempt { s, _ -> s.value }
    }

    @Benchmark fun noRetry(): Long = value

    @Benchmark fun inlineWriteLoop(): Long = policy.runWrite(ctx) { value }

    @Benchmark fun inlineReadLoop(): Long = policy.runRead { value }

    @Benchmark fun javaFacingNonCapturing(): Long = Retries.executeWrite(policy, ctx, this, READ)

    @Benchmark fun resilience4jCapturing(): Long = r4j.executeSupplier { value }

    @Benchmark fun resilience4jDecoratedOnce(bh: Blackhole) { bh.consume(decorated.get()) }
    private val decorated: Supplier<Long> by lazy { Retry.decorateSupplier(r4j) { value } }

    @Benchmark fun springRetryTemplate(): Long? = spring.execute(org.springframework.core.retry.Retryable { value })

    // ---- #10: the executors' per-command shape, through a TransactionStrategy and a StoreObserver, no database ----

    /** A strategy that does what OwnedTransactions does to the context (phases, observer calls), minus JDBC. */
    private val strategy = object : TransactionStrategy {
        override fun <R> inTransaction(ctx: AttemptContext, attempt: Int, work: ConnectionWork<R>): R {
            val o = ctx.observer
            ctx.phase = Phase.Acquire; o.phaseStarted(Phase.Acquire, attempt)
            ctx.phase = Phase.Begin; o.phaseStarted(Phase.Begin, attempt)
            ctx.phase = Phase.Execute; o.phaseStarted(Phase.Execute, attempt)
            val r = work.run(null)
            o.phaseStarted(Phase.Commit, attempt); ctx.phase = Phase.Commit
            ctx.phase = Phase.AfterCommit; o.phaseStarted(Phase.AfterCommit, attempt)
            return r
        }
        override fun <R> read(attempt: Int, work: ConnectionWork<R>): R = work.run(null)
        override fun afterCommit(ctx: AttemptContext, action: Runnable) = throw UnsupportedOperationException()
        override fun ownsTransaction() = true
    }

    /** The attempt's work, allocated once, as BatchExecutor's is. */
    private val work = ConnectionWork { _ -> ctx2.observer.flushed(CommandKind.UnitOfWork, 1, 1); value }
    private val ctx2 = AttemptContext()

    /** An observer that does something with every argument (counters), so its calls cannot be removed. */
    class Counting : StoreObserver {
        @JvmField var commands = 0L; @JvmField var phases = 0L; @JvmField var flushes = 0L; @JvmField var commits = 0L; @JvmField var nanos = 0L
        override fun commandStarted(kind: CommandKind) { commands++ }
        override fun phaseStarted(phase: Phase, attempt: Int) { phases += phase.ordinal + attempt }
        override fun flushed(kind: CommandKind, pages: Int, operations: Int) { flushes += pages + operations }
        override fun committed(kind: CommandKind, attempts: Int, elapsedNanos: Long) { commits += attempts; nanos += elapsedNanos }
    }
    private val counting = Counting()

    /** BatchExecutor.run's sequence, line for line: reset, commandStarted, runWrite over the strategy, committed. */
    private fun strategyLoop(obs: StoreObserver): Long {
        val c = ctx2
        c.reset(ownsTransaction = true)
        c.observer = obs
        c.kind = CommandKind.UnitOfWork
        val started = if (obs === StoreObserver.NONE) 0L else System.nanoTime()
        obs.commandStarted(CommandKind.UnitOfWork)
        val r = policy.runWrite(c) { attempt -> strategy.inTransaction(c, attempt, work) }
        if (obs !== StoreObserver.NONE) obs.committed(CommandKind.UnitOfWork, c.attempts, System.nanoTime() - started)
        return r
    }

    @Benchmark fun strategyWriteLoopDefaultObserver(): Long = strategyLoop(StoreObserver.NONE)

    @Benchmark fun strategyWriteLoopCountingObserver(bh: Blackhole): Long { val r = strategyLoop(counting); bh.consume(counting.phases); return r }
}
