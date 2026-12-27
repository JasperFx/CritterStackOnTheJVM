package net.jasperfx.blocks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * An action over posted items, run in the background by one worker in strict order, or by several. JasperFx's
 * {@code Block<T>}; how it differs is in {@code docs/jasperfx/BLOCKS.md}, and the measurements it was built on in
 * {@code docs/spikes/04-concurrency-primitives/FINDINGS.md}.
 *
 * <pre>{@code
 * try (var block = new Block<EventPage>(page -> apply(page))) {
 *     block.onError((page, failure) -> logger.log(ERROR, "A page failed", failure));
 *     block.post(page);
 *     block.waitForCompletion();
 * }
 * }</pre>
 *
 * <p>The workers are virtual threads that live only while there is work: a post starts one when fewer than
 * {@code parallelCount} are running, and a worker that finds nothing left ends. So an idle block has no thread, a post
 * wakes at most one, and a block that nobody closed leaks nothing. With one worker each item sees everything the
 * item before it wrote, though not on the same thread.
 */
public class Block<T> extends BlockBase<T> {
    /** The items a block holds before a post waits for room, unless given. */
    public static final int DEFAULT_BOUNDED_CAPACITY = 10_000;

    /**
     * The capacity of a block that never makes a post wait, and grows with what is posted. For an action that posts to
     * its own block, or a caller that must never wait.
     */
    public static final int UNBOUNDED = -1;

    private final BlockAction<? super T> action;
    private final int parallelCount;
    private final int capacity;
    private final ThreadFactory threads = Thread.ofVirtual().name("jasperfx-block").inheritInheritableThreadLocals(false).factory();
    private final ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();

    // One lock over everything below. A block built on one of the JDK's queues would have the queue's lock and one of its
    // own, for the count, the latch and the wait at the end. A ReentrantLock, not a monitor: its conditions are two.
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition room = lock.newCondition();
    private final Condition ended = lock.newCondition();
    private Object[] ring = new Object[16]; // a power of two long, grown up to what the capacity needs
    private int head;
    private int queued;
    private int running; // items inside the action
    private int waiting; // posts waiting for room
    private final List<Thread> workers;
    private boolean completed;
    private boolean stopped;
    private Throwable failure;

    private volatile BiConsumer<? super T, ? super Throwable> onError = Block::toStandardError;

    /** One worker, and room for {@link #DEFAULT_BOUNDED_CAPACITY} items. */
    public Block(BlockAction<? super T> action) {
        this(1, action);
    }

    /** With room for {@link #DEFAULT_BOUNDED_CAPACITY} items. */
    public Block(int parallelCount, BlockAction<? super T> action) {
        this(parallelCount, DEFAULT_BOUNDED_CAPACITY, action);
    }

    /**
     * @param parallelCount   how many items may run at once. One keeps the order they were posted in
     * @param boundedCapacity how many items may be queued before a post waits, or {@link #UNBOUNDED}
     */
    public Block(int parallelCount, int boundedCapacity, BlockAction<? super T> action) {
        if (parallelCount < 1) throw new IllegalArgumentException("A block needs at least one worker, not " + parallelCount);
        if (boundedCapacity < 1 && boundedCapacity != UNBOUNDED) {
            throw new IllegalArgumentException("A block needs room for at least one item, or Block.UNBOUNDED, not " + boundedCapacity);
        }
        this.parallelCount = parallelCount;
        this.capacity = boundedCapacity == UNBOUNDED ? Integer.MAX_VALUE : boundedCapacity;
        this.action = Objects.requireNonNull(action, "action");
        this.workers = new ArrayList<>(Math.min(parallelCount, 16));
    }

    @Override public void post(T item) {
        post(item, false);
    }

    /** A post from inside this block's own action that is made even after {@link #complete}: a retry during a drain. */
    void postAgain(T item) {
        post(item, true);
    }

    private void post(T item, boolean again) {
        Objects.requireNonNull(item, "item");
        Thread worker = null;
        lock.lock();
        try {
            while (true) {
                if (failure != null) {
                    throw new IllegalStateException("This block has failed and can no longer accept items. See the cause for the failure.", failure);
                }
                if (stopped || (completed && !again)) return;
                if (queued < capacity) break;
                waiting++;
                try {
                    room.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    // The signal that came with the interrupt, if one did, belongs to another post
                    room.signal();
                    var cancellation = new CancellationException("Interrupted while waiting for room in a block");
                    cancellation.initCause(e);
                    throw cancellation;
                } finally {
                    waiting--;
                }
            }
            if (queued == ring.length) grow();
            ring[(head + queued) & (ring.length - 1)] = item;
            queued++;
            if (workers.size() < parallelCount) workers.add(worker = threads.newThread(this::work));
        } finally {
            lock.unlock();
        }
        if (worker != null) start(worker);
    }

    private void start(Thread worker) {
        try {
            worker.setContextClassLoader(contextClassLoader);
            worker.start();
        } catch (Throwable e) {
            leave(worker); // no memory for a thread: the next post tries again
            throw e;
        }
    }

    private void work() {
        var self = Thread.currentThread();
        T item = null;
        while ((item = next(item != null)) != null) {
            try {
                action.execute(item);
            } catch (Throwable e) {
                if (!handled(item, e)) break;
            }
            // An interrupt the action left behind is not the next item's. One of cancel() finds no next item
            Thread.interrupted();
        }
        leave(self);
    }

    /** The next item, or null when the worker is to end. {@code finished} counts off the one before. */
    @SuppressWarnings("unchecked")
    private T next(boolean finished) {
        lock.lock();
        try {
            if (finished) running--;
            if (queued == 0) {
                // Leaving is part of the same look: a post after it finds a worker missing and starts one
                leave(Thread.currentThread());
                return null;
            }
            var item = (T) ring[head];
            ring[head] = null;
            head = (head + 1) & (ring.length - 1);
            queued--;
            running++;
            if (waiting > 0) room.signal();
            return item;
        } finally {
            lock.unlock();
        }
    }

    private void leave(Thread worker) {
        lock.lock();
        try {
            if (workers.remove(worker) && workers.isEmpty()) ended.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Whether the block was closed or cancelled, or has failed. */
    boolean stopped() {
        lock.lock();
        try {
            return stopped;
        } finally {
            lock.unlock();
        }
    }

    /** The threads there are now. */
    int workers() {
        lock.lock();
        try {
            return workers.size();
        } finally {
            lock.unlock();
        }
    }

    /** False when the callback failed too, which ends the block: it could only lose failures from here on. */
    private boolean handled(T item, Throwable e) {
        try {
            onError.accept(item, e);
            return true;
        } catch (Throwable callback) {
            var fault = new IllegalStateException("The error callback of a block failed", e);
            fault.addSuppressed(callback);
            lock.lock();
            try {
                running--;
                if (failure != null) return false;
                failure = fault;
                stop();
            } finally {
                lock.unlock();
            }
            try {
                onError.accept(null, fault);
            } catch (Throwable ignored) {
                // It has already shown that it cannot be relied on
            }
            return false;
        }
    }

    /** No more items, and none of those queued. Callers hold the lock. */
    private void stop() {
        completed = true;
        stopped = true;
        Arrays.fill(ring, null);
        queued = 0;
        room.signalAll();
    }

    @Override public void complete() {
        lock.lock();
        try {
            completed = true;
            room.signalAll();
        } finally {
            lock.unlock();
        }
    }

    @Override public void waitForCompletion() throws InterruptedException {
        lock.lock();
        try {
            assertNotItsOwnWorker();
            complete();
            while (!workers.isEmpty()) ended.await();
        } finally {
            lock.unlock();
        }
    }

    @Override public boolean waitForCompletion(Duration timeout) throws InterruptedException {
        var left = Durations.nanos(timeout);
        lock.lock();
        try {
            assertNotItsOwnWorker();
            complete();
            while (!workers.isEmpty()) {
                if (left <= 0) return false;
                left = ended.awaitNanos(left);
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void assertNotItsOwnWorker() {
        if (workers.contains(Thread.currentThread())) {
            throw new IllegalStateException("An action cannot wait for its own block to complete: it would wait for itself.");
        }
    }

    @Override public void close() {
        lock.lock();
        try {
            stop();
        } finally {
            lock.unlock();
        }
    }

    @Override public void cancel() {
        lock.lock();
        try {
            stop();
            workers.forEach(Thread::interrupt);
        } finally {
            lock.unlock();
        }
    }

    @Override public int count() {
        lock.lock();
        try {
            return queued + running + waiting;
        } finally {
            lock.unlock();
        }
    }

    /**
     * What ended this block for good, or null. A block fails only when its error callback throws: from then on it works
     * on nothing, and every {@link #post} throws, so that those who post find out.
     */
    public Throwable failure() {
        lock.lock();
        try {
            return failure;
        } finally {
            lock.unlock();
        }
    }

    @Override public BiConsumer<? super T, ? super Throwable> onError() {
        return onError;
    }

    @Override public Block<T> onError(BiConsumer<? super T, ? super Throwable> onError) {
        this.onError = Objects.requireNonNull(onError, "onError");
        return this;
    }

    private void grow() {
        var next = new Object[ring.length * 2];
        for (var i = 0; i < queued; i++) next[i] = ring[(head + i) & (ring.length - 1)];
        ring = next;
        head = 0;
    }

    // Not the item: it may hold data that belongs in no log
    static void toStandardError(Object item, Throwable e) {
        System.err.println("JasperFx block: error processing an item" + (item == null ? "" : " of type " + item.getClass().getName()));
        e.printStackTrace();
    }
}
