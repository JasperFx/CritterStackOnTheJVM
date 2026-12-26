package net.jasperfx.events.tags;

import java.util.Objects;

/**
 * One value of a tag type, in a {@link TagValuePage}: JasperFx's {@code TagValueSummary}.
 *
 * @param value the value's text as {@link TagValueCodec#format} writes it, which the {@code tagValues} filter of an
 *     {@link net.jasperfx.events.EventQuery} and {@link TagValueQuery#after()} take back
 * @param eventCount how many events that are not archived carry the value, within the query's tenant
 * @param firstSequence the lowest sequence of those events
 * @param lastSequence the highest sequence of those events: when the value was last touched
 */
public record TagValueSummary(String value, long eventCount, long firstSequence, long lastSequence) {
    public TagValueSummary {
        Objects.requireNonNull(value, "value");
    }
}
