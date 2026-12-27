package net.jasperfx.blocks;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * Gathers posted items into batches and posts each batch to a block behind it: when it has {@code batchSize} items, or
 * when its first item has waited for the timeout, whichever comes first. JasperFx's {@code BatchingChannel<T>}.
 *
 * <p>The timeout is the greatest age of a batch, not a quiet period: items that keep arriving do not put it off
 * (wolverine#3490). Batches are posted in order, one at a time, and where the block behind is full the channel fills up
 * too, until a {@link #post} waits.
 *
 * <p>The channel ends together with the block behind it: {@link #waitForCompletion} posts the last batch, however small,
 * and then waits for that block, and {@link #close} and {@link #cancel} end both.
 */
public final class BatchingChannel<T> extends BlockBase<T> {
    /** The size of a batch, unless given. */
    public static final int DEFAULT_BATCH_SIZE = 100;

    private final long timeout;
    private final BlockBase<List<T>> downstream;
    private final int batchSize;
    private final int capacity;
    private final ThreadFactory threads = Thread.ofVirtual().name("jasperfx-batching").inheritInheritableThreadLocals(false).factory();

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition due = lock.newCondition(); // for the one thread that posts batches
    private final Condition room = lock.newCondition();
    private final Condition ended = lock.newCondition();
    private final ArrayDeque<T> items = new ArrayDeque<>();
    private Thread worker; // lives while there are items
    private int posting; // items of the batch that is on its way to the block behind
    private int waiting; // posts waiting for room
    private int flush; // items from the front that go out without waiting for the timeout
    private boolean completed;
    private Throwable failure;

    private volatile BiConsumer<? super T, ? super Throwable> onError = Block::toStandardError;

    /** Batches of {@link #DEFAULT_BATCH_SIZE}. */
    public BatchingChannel(Duration timeout, BlockBase<List<T>> downstream) {
        this(timeout, downstream, DEFAULT_BATCH_SIZE);
    }

    public BatchingChannel(Duration timeout, BlockBase<List<T>> downstream, int batchSize) {
        if (batchSize < 1) throw new IllegalArgumentException("A batch needs at least one item, not " + batchSize);
        this.timeout = Durations.nanos(timeout);
        this.downstream = Objects.requireNonNull(downstream, "downstream");
        this.batchSize = batchSize;
        this.capacity = Math.max(batchSize, Block.DEFAULT_BOUNDED_CAPACITY);
    }

    @Override public void post(T item) {
        Objects.requireNonNull(item, "item");
        lock.lock();
        try {
            while (true) {
                if (failure != null) {
                    throw new IllegalStateException("This channel has failed and can no longer accept items. See the cause for the failure.", failure);
                }
                if (completed) return;
                if (items.size() < capacity) break;
                waiting++;
                try {
                    room.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    var cancellation = new CancellationException("Interrupted while waiting for room in a batching channel");
                    cancellation.initCause(e);
                    throw cancellation;
                } finally {
                    waiting--;
                }
            }
            items.add(item);
            if (worker == null) {
                var started = threads.newThread(this::work);
                started.start();
                worker = started;
            } else if (items.size() == batchSize) {
                due.signal();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Posts what was posted here before this call without waiting for a full batch or the timeout. Items posted after it
     * are a new batch.
     */
    public void triggerBatch() {
        lock.lock();
        try {
            flush = items.size();
            if (flush > 0) due.signal();
        } finally {
            lock.unlock();
        }
    }

    private void work() {
        List<T> batch;
        while ((batch = next()) != null) {
            try {
                downstream.post(batch);
            } catch (Throwable e) {
                for (var item : batch) if (!handled(item, e)) break;
            }
        }
    }

    /** Waits for the next batch to be due and takes it, or returns null when there is nothing left to wait for. */
    private List<T> next() {
        lock.lock();
        try {
            posting = 0;
            var left = timeout;
            while (!items.isEmpty() && items.size() < batchSize && flush == 0 && !completed && left > 0) {
                try {
                    left = due.awaitNanos(left);
                } catch (InterruptedException e) {
                    // From cancel(), which has emptied the channel; any other has nobody to answer to
                }
            }
            if (items.isEmpty()) {
                worker = null;
                ended.signalAll();
                return null;
            }
            var size = Math.min(items.size(), flush > 0 ? Math.min(flush, batchSize) : batchSize);
            var batch = new ArrayList<T>(size);
            for (var i = 0; i < size; i++) batch.add(items.poll());
            flush = Math.max(0, flush - size);
            posting = size;
            if (waiting > 0) room.signalAll();
            return batch;
        } finally {
            lock.unlock();
        }
    }

    private boolean handled(T item, Throwable e) {
        try {
            onError.accept(item, e);
            return true;
        } catch (Throwable callback) {
            var fault = new IllegalStateException("The error callback of a batching channel failed", e);
            fault.addSuppressed(callback);
            lock.lock();
            try {
                failure = fault;
                stop();
            } finally {
                lock.unlock();
            }
            return false;
        }
    }

    /** No more items, and none of those that wait for their batch. Callers hold the lock. */
    private void stop() {
        completed = true;
        items.clear();
        flush = 0;
        due.signal();
        room.signalAll();
    }

    @Override public void complete() {
        lock.lock();
        try {
            completed = true;
            due.signal();
            room.signalAll();
        } finally {
            lock.unlock();
        }
    }

    @Override public void waitForCompletion() throws InterruptedException {
        lock.lock();
        try {
            complete();
            while (worker != null) ended.await();
        } finally {
            lock.unlock();
        }
        downstream.waitForCompletion();
    }

    @Override public boolean waitForCompletion(Duration timeout) throws InterruptedException {
        var left = Durations.nanos(timeout);
        lock.lock();
        try {
            complete();
            while (worker != null) {
                if (left <= 0) return false;
                left = ended.awaitNanos(left);
            }
        } finally {
            lock.unlock();
        }
        return downstream.waitForCompletion(Duration.ofNanos(left));
    }

    @Override public void close() {
        lock.lock();
        try {
            stop();
        } finally {
            lock.unlock();
        }
        downstream.close();
    }

    @Override public void cancel() {
        lock.lock();
        try {
            stop();
            if (worker != null) worker.interrupt();
        } finally {
            lock.unlock();
        }
        downstream.cancel();
    }

    /** The items waiting for their batch or on their way, and what the block behind has not finished, a batch counting as one. */
    @Override public int count() {
        int here;
        lock.lock();
        try {
            here = items.size() + posting + waiting;
        } finally {
            lock.unlock();
        }
        return here + downstream.count();
    }

    /** Told of each item of a batch the block behind did not take. What fails inside that block is told to its own callback. */
    @Override public BiConsumer<? super T, ? super Throwable> onError() {
        return onError;
    }

    @Override public BatchingChannel<T> onError(BiConsumer<? super T, ? super Throwable> onError) {
        this.onError = Objects.requireNonNull(onError, "onError");
        return this;
    }
}
