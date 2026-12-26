package net.jasperfx.events.daemon;

/** A projection shard failed to stop in time. JasperFx's {@code ShardStopException}. */
public class ShardStopException extends RuntimeException {
    public ShardStopException(String projectionIdentity, Throwable cause) {
        super("Failure while trying to stop '" + projectionIdentity + "'", cause);
    }
}
