package net.jasperfx.blocks;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/**
 * Waits for the first state a {@link WatchedObservable} publishes that is an {@code S} and matches, for no longer than a
 * timeout. JasperFx's {@code ConditionalWaiter}. It listens from its construction on, so construct it before starting
 * what it waits for, and it stops listening as soon as it has its state or its time is up.
 */
public final class ConditionalWaiter<T, S extends T> {
    private final CompletableFuture<S> completion = new CompletableFuture<>();
    private boolean found; // read and written by the observable's one worker only

    public ConditionalWaiter(Class<S> type, Predicate<? super S> match, WatchedObservable<T> parent, Duration timeout) {
        var subscription = parent.subscribe(state -> {
            if (found || !type.isInstance(state) || !match.test(type.cast(state))) return;
            // Completed on a thread of its own: what the application hangs on the future must not hold up the publisher.
            // The next state can be here before that thread is, so the first match is remembered
            found = true;
            completion.completeAsync(() -> type.cast(state), Thread::startVirtualThread);
        });
        completion.whenComplete((state, failure) -> subscription.close());
        CompletableFuture.delayedExecutor(Durations.nanos(timeout), TimeUnit.NANOSECONDS, Thread::startVirtualThread).execute(() ->
            completion.completeExceptionally(new TimeoutException("Did not reach the expected state or message in time")));
    }

    /** Completed with the state, or with a {@link TimeoutException}. */
    public CompletableFuture<S> completion() {
        return completion;
    }

    /** Blocks until the state was published. */
    public S await() throws TimeoutException, InterruptedException {
        try {
            return completion.get();
        } catch (ExecutionException e) {
            if (e.getCause() instanceof TimeoutException timeout) throw timeout;
            throw new IllegalStateException(e.getCause());
        }
    }
}
