package net.jasperfx.blocks;

import java.time.Duration;
import java.util.function.BiConsumer;

/**
 * Something items are posted to and worked on in the background: a {@link Block}, a chain of them ({@link BlockSet}) or a
 * {@link BatchingChannel}. JasperFx's {@code IBlock<T>} and {@code BlockBase<T>}.
 *
 * <p>Every call may be made from any thread. Those that wait ({@link #post} on a full block, {@link #waitForCompletion})
 * block the calling thread, which is what a virtual thread is for.
 *
 * <p>There are three ways to end one:
 * <ul>
 *   <li>{@link #waitForCompletion}: what was posted is worked off first. The orderly end.
 *   <li>{@link #close}: what is queued is dropped, and an item that is running is left to finish.
 *   <li>{@link #cancel}: the same, and the threads of the running items are interrupted.
 * </ul>
 *
 * <p><b>An interrupt is not harmless to an item that is talking to a database.</b> A virtual thread interrupted while it
 * reads from a socket has the socket closed under it by the JDK, so the connection is lost. That is why only
 * {@link #cancel} interrupts.
 */
public abstract class BlockBase<T> implements AutoCloseable {
    BlockBase() {
    }

    /**
     * Hands over an item and returns. The item is never worked on by the calling thread. Where the block is bounded and
     * full, the call waits for room.
     *
     * <p>A post after the block was completed or closed is dropped quietly, and so is one that was waiting for room when
     * that happened. An action must not post to its own bounded block: with the block full, it would wait for itself.
     *
     * @throws IllegalStateException when the block has failed for good, with the failure as its cause
     * @throws java.util.concurrent.CancellationException when the thread is interrupted while it waits for room. The item
     *         was not posted, and the thread's interrupt status is still set
     */
    public abstract void post(T item);

    /** Accepts no more items. What was posted before is still worked off, by the block's own workers. Does not wait. */
    public abstract void complete();

    /** {@link #complete}, then waits until every item is done. Returns quietly for a block that failed or was closed. */
    public abstract void waitForCompletion() throws InterruptedException;

    /**
     * The same, waiting no longer than {@code timeout}.
     *
     * @return false when items were still queued or running at the end of it. They go on; {@link #cancel} stops them
     */
    public abstract boolean waitForCompletion(Duration timeout) throws InterruptedException;

    /** The items posted and not finished: those queued, those running, and those whose post is waiting for room. */
    public abstract int count();

    /**
     * Told of every exception an item's work ends in. The worker goes on with the next item. Assign this to real logging:
     * unless set, the failure goes to standard error.
     *
     * <p>If the callback itself throws, the block has failed for good: see {@link Block#failure}.
     */
    public abstract BiConsumer<? super T, ? super Throwable> onError();

    /** Sets the callback. For a chain it is that of the stage items are posted to; each stage has its own. */
    public abstract BlockBase<T> onError(BiConsumer<? super T, ? super Throwable> onError);

    /** Accepts no more items and drops those that are queued. A running item is left to finish. Does not wait. */
    @Override public abstract void close();

    /** {@link #close}, and interrupts the threads of the items that are running. Does not wait. */
    public abstract void cancel();

    /** A stage in front of this block with one worker: {@code transformation} is applied in order, its results posted here. */
    public <R> BlockBase<R> pushUpstream(BlockTransformation<? super R, ? extends T> transformation) {
        return pushUpstream(1, transformation);
    }

    /** A stage in front of this block with {@code parallelCount} workers. With more than one the order is not kept. */
    public <R> BlockBase<R> pushUpstream(int parallelCount, BlockTransformation<? super R, ? extends T> transformation) {
        return new BlockSet<>(new Block<R>(parallelCount, item -> {
            var transformed = transformation.transform(item);
            if (transformed != null) post(transformed);
        }), this);
    }
}
