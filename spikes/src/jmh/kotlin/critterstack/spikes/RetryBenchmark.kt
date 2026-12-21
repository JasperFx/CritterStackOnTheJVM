package critterstack.spikes

import critterstack.weasel.*

import critterstack.storage.*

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
}
