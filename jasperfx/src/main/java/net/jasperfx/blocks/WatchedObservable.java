package net.jasperfx.blocks;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Publishes states to whoever subscribed, in order, on a thread of its own. JasperFx's {@code WatchedObservable<T>}. An
 * observer that throws is logged and does not keep the others from being told.
 */
public final class WatchedObservable<T> implements AutoCloseable {
    /** Ends a subscription when closed. */
    @FunctionalInterface
    public interface Subscription extends AutoCloseable {
        @Override void close();
    }

    private final Logger logger;
    private final CopyOnWriteArrayList<Consumer<? super T>> observers = new CopyOnWriteArrayList<>();
    private final Block<T> block = new Block<>(this::tell);

    public WatchedObservable(Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** Tells {@code observer} of every state published from now on. The same observer twice is told once. */
    public Subscription subscribe(Consumer<? super T> observer) {
        observers.addIfAbsent(Objects.requireNonNull(observer, "observer"));
        return () -> observers.remove(observer);
    }

    /** Hands the state over and returns. */
    public void publish(T state) {
        block.post(state);
    }

    private void tell(T state) {
        for (var observer : observers) {
            try {
                observer.accept(state);
            } catch (Exception e) {
                logger.log(Level.ERROR, "Failed to notify subscriber " + observer + " of state " + state, e);
            }
        }
    }

    /** Publishes nothing more, the states still queued included, and lets go of the observers. */
    @Override public void close() {
        observers.clear();
        block.close();
    }

    int observers() {
        return observers.size();
    }
}
