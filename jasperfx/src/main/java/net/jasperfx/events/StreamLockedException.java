package net.jasperfx.events;

import net.jasperfx.ConcurrencyException;

/**
 * A fetch for writing could not read its stream, which another transaction probably holds locked: JasperFx's
 * {@code StreamLockedException}. The read waited for the row until the command timeout, or the session's
 * transaction had already failed.
 */
public class StreamLockedException extends ConcurrencyException {
    private final Object streamId;

    public StreamLockedException(Object streamId, Throwable cause) {
        super("Stream '" + streamId + "' may be locked for updates; retry the operation, or reduce the number of concurrent writers",
            null, streamId, cause);
        this.streamId = streamId;
    }

    /** The stream's id or key. */
    public Object streamId() { return streamId; }
}
