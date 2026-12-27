package net.jasperfx.blocks;

import java.time.Duration;
import java.util.function.BiConsumer;

/**
 * A stage and the block it posts to, as one: what {@link BlockBase#pushUpstream} returns. JasperFx's {@code BlockSet<T>}.
 * Ending it ends the whole chain, from the stage items are posted to downwards.
 */
public final class BlockSet<T> extends BlockBase<T> {
    private final BlockBase<T> top;
    private final BlockBase<?> downstream;

    BlockSet(BlockBase<T> top, BlockBase<?> downstream) {
        this.top = top;
        this.downstream = downstream;
    }

    @Override public void post(T item) {
        top.post(item);
    }

    /** Completes the stage items are posted to. The stages behind it are completed in turn by {@link #waitForCompletion}. */
    @Override public void complete() {
        top.complete();
    }

    @Override public void waitForCompletion() throws InterruptedException {
        top.waitForCompletion();
        downstream.waitForCompletion();
    }

    @Override public boolean waitForCompletion(Duration timeout) throws InterruptedException {
        var end = System.nanoTime() + Math.min(Durations.nanos(timeout), Long.MAX_VALUE / 2);
        return top.waitForCompletion(timeout) && downstream.waitForCompletion(Duration.ofNanos(end - System.nanoTime()));
    }

    /** The items of the whole chain: one that has moved on to a later stage is not finished. */
    @Override public int count() {
        return top.count() + downstream.count();
    }

    @Override public BiConsumer<? super T, ? super Throwable> onError() {
        return top.onError();
    }

    @Override public BlockSet<T> onError(BiConsumer<? super T, ? super Throwable> onError) {
        top.onError(onError);
        return this;
    }

    @Override public void close() {
        top.close();
        downstream.close();
    }

    @Override public void cancel() {
        top.cancel();
        downstream.cancel();
    }
}
