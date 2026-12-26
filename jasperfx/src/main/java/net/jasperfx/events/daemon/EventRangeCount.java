package net.jasperfx.events.daemon;

/**
 * How many events a store holds in one range of the sequence. JasperFx's {@code EventRangeCount}.
 *
 * @param tenantId the tenant partition counted, or null for store-global
 * @param after    the exclusive floor of the range
 * @param upTo     the inclusive ceiling of the range
 * @param count    the events in it
 */
public record EventRangeCount(String tenantId, long after, long upTo, long count) {
}
