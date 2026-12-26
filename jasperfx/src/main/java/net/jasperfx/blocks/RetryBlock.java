package net.jasperfx.blocks;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/**
 * Runs a handler for each posted item, one after another, and again after a pause when it fails, up to
 * {@link #maximumAttempts}. JasperFx's {@code RetryBlock<T>}.
 *
 * <p>What fails is logged with the item's {@code toString()}, as JasperFx logs it; an item given up is logged too.
 */
public final class RetryBlock<T> implements AutoCloseable {
    private static final class Item<T> {
        final T message;
        int attempts;

        Item(T message) {
            this.message = message;
        }
    }

    private final BlockAction<? super T> handler;
    private final Logger logger;
    // Unbounded: a failed item is posted again from inside the action, which must never wait for room
    private final Block<Item<T>> block = new Block<>(1, Block.UNBOUNDED, this::execute);

    private volatile int maximumAttempts = 3;
    private volatile List<Duration> pauses = List.of(Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250));
    private volatile Predicate<? super Throwable> shouldRetry;
    private volatile BiConsumer<? super T, ? super Throwable> onTerminalFailure;

    public RetryBlock(BlockAction<? super T> handler, Logger logger) {
        this.handler = Objects.requireNonNull(handler, "handler");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** How often an item is attempted in the background before it is discarded. 3 by default. */
    public int maximumAttempts() { return maximumAttempts; }

    public RetryBlock<T> maximumAttempts(int maximumAttempts) { this.maximumAttempts = maximumAttempts; return this; }

    /** The pause before each background attempt, the first included; the last one is used from there on. */
    public List<Duration> pauses() { return pauses; }

    public RetryBlock<T> pauses(Duration... pauses) { this.pauses = List.of(pauses); return this; }

    /**
     * Whether a failure is worth another attempt. False ends the attempts for that item at once and hands it to
     * {@link #onTerminalFailure}. Null, the default, is always; so is a predicate that throws.
     */
    public Predicate<? super Throwable> shouldRetry() { return shouldRetry; }

    public RetryBlock<T> shouldRetry(Predicate<? super Throwable> shouldRetry) { this.shouldRetry = shouldRetry; return this; }

    /**
     * Told of an item given up because {@link #shouldRetry} said so. Not of one that ran out of attempts. What the callback
     * throws is logged.
     */
    public BiConsumer<? super T, ? super Throwable> onTerminalFailure() { return onTerminalFailure; }

    public RetryBlock<T> onTerminalFailure(BiConsumer<? super T, ? super Throwable> onTerminalFailure) {
        this.onTerminalFailure = onTerminalFailure;
        return this;
    }

    /** Hands the item over and returns. It is first attempted after the first of the {@link #pauses}. */
    public void post(T message) {
        block.post(new Item<>(message));
    }

    /**
     * Attempts the item once on the calling thread, and hands it over for the background attempts when that fails. JasperFx's
     * {@code PostAsync}.
     */
    public void postInline(T message) {
        if (block.stopped()) return;
        try {
            handler.execute(message);
        } catch (Throwable e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (isTerminal(e)) {
                abandon(message, e, 1);
                return;
            }
            logger.log(Level.ERROR, "Error while trying to retry " + message, e);
            post(message);
        }
    }

    /** The pause before background attempt {@code attempt}, counted from 1. */
    public Duration determinePauseTime(int attempt) {
        var pauses = this.pauses;
        if (pauses.isEmpty()) return Duration.ZERO;
        return pauses.get(Math.min(attempt, pauses.size()) - 1);
    }

    private void execute(Item<T> item) {
        try {
            item.attempts++;
            Thread.sleep(determinePauseTime(item.attempts));
            handler.execute(item.message);
            logger.log(Level.DEBUG, () -> "Completed " + item.message);
        } catch (Throwable e) {
            var stopped = block.stopped();
            if (!stopped && isTerminal(e)) {
                abandon(item.message, e, item.attempts);
                return;
            }
            logger.log(Level.ERROR, "Error while trying to retry " + item.message, e);
            if (stopped) return;
            if (item.attempts < maximumAttempts) {
                block.postAgain(item);
            } else {
                logger.log(Level.INFO, () -> "Discarding message " + item.message + " after " + item.attempts + " attempts");
            }
        }
    }

    private boolean isTerminal(Throwable e) {
        var shouldRetry = this.shouldRetry;
        if (shouldRetry == null) return false;
        try {
            return !shouldRetry.test(e);
        } catch (RuntimeException broken) {
            // It says nothing about the failure itself, so the item is retried rather than dropped
            logger.log(Level.ERROR, "shouldRetry threw while classifying a failure; treating the failure as transient", broken);
            return false;
        }
    }

    private void abandon(T message, Throwable e, int attempts) {
        logger.log(Level.ERROR, "Terminal failure for " + message + " after " + attempts + " attempt(s); no further attempts will be made", e);
        var onTerminalFailure = this.onTerminalFailure;
        if (onTerminalFailure == null) return;
        try {
            onTerminalFailure.accept(message, e);
        } catch (RuntimeException broken) {
            logger.log(Level.ERROR, "Error in the onTerminalFailure callback for " + message, broken);
        }
    }

    /** Accepts no more items and waits for those posted, their retries included. */
    public void drain() throws InterruptedException {
        block.waitForCompletion();
    }

    /** The same, waiting no longer than {@code timeout}. False when there was still work at the end of it. */
    public boolean drain(Duration timeout) throws InterruptedException {
        return block.waitForCompletion(timeout);
    }

    /** Accepts no more items and drops those that are queued, retries included. A running attempt is left to finish. */
    @Override public void close() {
        block.close();
    }

    /** {@link #close}, and interrupts the running attempt or its pause. */
    public void cancel() {
        block.cancel();
    }
}
