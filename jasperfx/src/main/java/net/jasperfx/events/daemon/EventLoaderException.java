package net.jasperfx.events.daemon;

import net.jasperfx.events.EventDatabase;
import net.jasperfx.projections.ShardName;

/** Loading a shard's next page of events failed. JasperFx's {@code EventLoaderException}. */
public class EventLoaderException extends RuntimeException {
    public EventLoaderException(ShardName name, EventDatabase database, Throwable cause) {
        super("Failure while trying to load events for projection shard '" + name + "@" + database.identifier() + "'", cause);
    }
}
