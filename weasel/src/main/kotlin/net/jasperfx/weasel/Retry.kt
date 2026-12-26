package net.jasperfx.weasel


/**
 * Mutable per-unit-of-work attempt state the executor writes and the retry loop reads. Owned by the caller and
 * reused, so the loop allocates nothing: no context object, no counters, no lambda.
 */
class AttemptContext {
    @JvmField var phase: Phase = Phase.Acquire
    @JvmField var ownsTransaction: Boolean = true
    @JvmField var attempts: Int = 0
    @JvmField var lastOutcome: Outcome? = null
    /** The SQL itself may contain COMMIT (or a false positive like CASE..END): never "died uncommitted". */
    @JvmField var sqlMayCommit: Boolean = false
    /** True once the current attempt started sending writes (joined mode marks rollback-only only then). */
    @JvmField var sentWrites: Boolean = false
    /** After-commit actions registered during the current attempt (owned mode). */
    @JvmField var afterCommitActions: ArrayList<Runnable>? = null
    /** Replays already spent on a timeout before commit (capped by WriteRetryRules.maxTimeoutReplays). */
    @JvmField var timeoutReplays: Int = 0
    /**
     * Told about every phase and failed attempt (#10). Set by whoever owns the context (an executor, a pipeline) before
     * the first attempt; [reset] leaves it alone. [StoreObserver.NONE] by default, which costs nothing.
     */
    @JvmField var observer: StoreObserver = StoreObserver.NONE
    /** What the attempts are for, for the observer's callbacks. */
    @JvmField var kind: CommandKind = CommandKind.UnitOfWork

    fun reset(ownsTransaction: Boolean) { phase = Phase.Acquire; this.ownsTransaction = ownsTransaction; attempts = 0; lastOutcome = null; sqlMayCommit = false; sentWrites = false; timeoutReplays = 0 }
}

/**
 * Retry policy: Marten's defaults are 3 retries (4 attempts) at 50, 100, 200 ms, exponential, no jitter.
 *
 * Binary-compatibility note: [runWrite] and [runRead] are public `inline` functions, so their bodies are copied into
 * callers. They are kept to the loop itself; every decision is in a `@PublishedApi internal` non-inline helper that
 * can change without recompiling callers.
 */
class RetryPolicy @JvmOverloads constructor(
    @JvmField val maxAttempts: Int = 4,
    @JvmField val baseDelayMs: Long = 50,
    @JvmField val rules: WriteRetryRules = WriteRetryRules.Default,
    /** Test hook: a sleeper that records delays instead of sleeping. */
    @JvmField val sleeper: Sleeper = Sleeper.Thread,
) {
    fun interface Sleeper { fun sleep(ms: Long); companion object { @JvmField val Thread = Sleeper { java.lang.Thread.sleep(it) } } }

    @PublishedApi
    internal fun shouldRetryWrite(e: Throwable, ctx: AttemptContext, attempt: Int): Boolean {
        val acc = WriteRetryClassifier.Acc()
        WriteRetryClassifier.walk(e, acc, 0)
        val o = WriteRetryClassifier.decide(acc, ctx.phase, rules, ctx.ownsTransaction && !ctx.sqlMayCommit)
        ctx.lastOutcome = o
        ctx.observer.attemptFailed(ctx.kind, attempt, o, e)
        // A caller-owned transaction cannot be replaced, so it is never retried (fixes the Marten edge in baseline §4.7).
        if (!ctx.ownsTransaction) return false
        if (o == Outcome.DiedUncommitted && acc.sawTimeout) {
            if (ctx.timeoutReplays >= rules.maxTimeoutReplays) return false
            ctx.timeoutReplays++
        }
        if (o == Outcome.StaleSnapshot && unsafeReplayStaleSnapshot) return attempt < maxAttempts
        return attempt < maxAttempts && WriteRetryClassifier.isRetryable(o)
    }

    /**
     * Test-only switch reproducing Marten #5528: replay the BUILT batch on 40001. Never on in a real configuration;
     * it exists for spike 2's negative control.
     */
    @JvmField var unsafeReplayStaleSnapshot = false

    @PublishedApi
    internal fun shouldRetryRead(e: Throwable, attempt: Int): Boolean =
        attempt < maxAttempts && ReadRetryClassifier.shouldRetry(e)

    @PublishedApi
    internal fun pause(attempt: Int) {
        if (baseDelayMs > 0) sleeper.sleep(baseDelayMs shl (attempt - 1)) // a virtual thread unmounts here
    }

    companion object {
        /** #5528: RepeatableRead and above are attempted once. */
        @JvmField val Once = RetryPolicy(maxAttempts = 1)
    }
}

/** Write retry loop. `block` receives the 1-based attempt; it must set `ctx.phase` as it goes. */
inline fun <R> RetryPolicy.runWrite(ctx: AttemptContext, block: (attempt: Int) -> R): R {
    var attempt = 1
    while (true) {
        ctx.attempts = attempt
        try {
            return block(attempt)
        } catch (e: Exception) {
            if (!shouldRetryWrite(e, ctx, attempt)) throw e
        }
        pause(attempt++)
    }
}

/** Read retry loop: covers opening the cursor only. */
inline fun <R> RetryPolicy.runRead(block: (attempt: Int) -> R): R {
    var attempt = 1
    while (true) {
        try {
            return block(attempt)
        } catch (e: Exception) {
            if (!shouldRetryRead(e, attempt)) throw e
        }
        pause(attempt++)
    }
}

/**
 * Java-facing overloads, Polly-style: pass a `static final` non-capturing function and explicit state, and nothing is
 * allocated per call (a non-capturing lambda is a singleton, JLS §15.27.4 + InnerClassLambdaMetafactory).
 */
object Retries {
    /** `(state, attempt) -> R` with a primitive attempt, so nothing is boxed (BiFunction<S, Int, R> would box). */
    fun interface Attempt<S, R> { fun apply(state: S, attempt: Int): R }

    @JvmStatic
    fun <S, R> executeWrite(policy: RetryPolicy, ctx: AttemptContext, state: S, fn: Attempt<S, R>): R =
        policy.runWrite(ctx) { fn.apply(state, it) }

    @JvmStatic
    fun <S, R> executeRead(policy: RetryPolicy, state: S, fn: Attempt<S, R>): R =
        policy.runRead { fn.apply(state, it) }
}
