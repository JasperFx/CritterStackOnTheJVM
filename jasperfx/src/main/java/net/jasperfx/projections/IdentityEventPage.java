package net.jasperfx.projections;

import java.util.List;
import net.jasperfx.events.EventEnvelope;

/**
 * The events of one identity that a request found.
 *
 * @param source    where they were read from
 * @param exact     whether they are exactly the identity's events in the window read
 * @param nextAfter the sequence to ask after for the next page
 * @param truncated whether more may follow
 */
public record IdentityEventPage(
    List<EventEnvelope<?>> events, IdentityEventSource source, boolean exact, long nextAfter, boolean truncated) {
}
