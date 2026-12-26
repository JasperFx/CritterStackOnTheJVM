package net.jasperfx.events.daemon.highwater;

import java.time.Duration;

/**
 * What the high-water agent waits on between two polls. JasperFx's {@code IDaemonWakeup}: an implementation
 * returns when the timeout has passed or sooner, when it has reason to think events arrived.
 *
 * <p>The contract only. The plain timed wait ({@code TaskDelayDaemonWakeup}) belongs with the agent that calls
 * it, in the daemon.
 */
public interface DaemonWakeup extends AutoCloseable {
    /**
     * Blocks until the timeout has passed or the wake-up fires.
     *
     * @throws InterruptedException when the waiting thread is interrupted, which is how the daemon stops it
     */
    void await(Duration timeout) throws InterruptedException;

    @Override default void close() {
    }
}
