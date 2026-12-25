package net.jasperfx.events;

import java.util.List;

/**
 * One page of the events an {@link EventQuery} matches: JasperFx's {@code PagedEvents}.
 *
 * @param events the events of this page, by sequence ascending
 * @param totalCount how many events the query matches across every page, the same on each page
 * @param pageNumber the page this is, counted from 1; a query that asks for a page below 1 is given page 1
 * @param pageSize the page size the query asked for
 */
public record PagedEvents(List<EventEnvelope<?>> events, long totalCount, int pageNumber, int pageSize) {
    public PagedEvents {
        events = List.copyOf(events);
    }
}
