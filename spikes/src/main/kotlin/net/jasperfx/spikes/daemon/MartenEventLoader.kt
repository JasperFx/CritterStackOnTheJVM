package net.jasperfx.spikes.daemon

import net.jasperfx.events.daemon.EventLoader
import net.jasperfx.events.daemon.EventRequest
import net.jasperfx.marten.DocumentStore
import net.jasperfx.projections.EventPage
import net.jasperfx.weasel.BatchedQuery
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.QueryHandler
import java.sql.ResultSet

/**
 * One page of events in one round trip: Marten's `EventLoader`, its normal strategy. The two others, for a filter that
 * matches few events of a long range, are left out.
 *
 * Marten filters by the event types a projection handles, and the store's registry knows their aliases.
 */
class MartenEventLoader(private val store: DocumentStore, handledEventTypes: Set<Class<*>>) : EventLoader {
    private val aliases: Array<String?> =
        handledEventTypes.map { store.events.registry.eventMappingFor(it).eventTypeName() }.toTypedArray()

    override fun load(request: EventRequest): EventPage {
        val page = EventPage(request.floor()).highWaterMark(request.highWater())
        val query = BatchedQuery(store.ownedTransactions, store.readPolicy, store.compositeCache)
        query.commandTimeoutMillis = store.options.commandTimeout.toMillis()
        query.enlist(PageRead(request, page))
        query.execute()
        page.calculateCeiling(request.batchSize(), request.highWater())
        return page
    }

    private inner class PageRead(private val request: EventRequest, private val page: EventPage) : QueryHandler<EventPage> {
        override fun configureCommand(builder: CommandBuilder) {
            val events = store.events
            events.appendEventColumns(builder.append("select ")).append(", s.type as stream_type from ").appendIdentifier(events.eventsTable)
                .append(" as d inner join ").appendIdentifier(events.streamsTable).append(" as s on d.stream_id = s.id")
            if (events.conjoined) builder.append(" and d.tenant_id = s.tenant_id")
            builder.append(" where d.seq_id > ").appendParameter(request.floor())
                .append(" and d.seq_id <= ").appendParameter(request.highWater())
            if (aliases.isNotEmpty()) builder.append(" and d.type = ANY(").appendParameter(aliases).append(")")
            builder.append(" and d.is_archived = FALSE and d.is_skipped = FALSE order by d.seq_id limit ").append(request.batchSize()) // sql-gate: an int from the shard's options, inlined as Marten inlines it
        }

        override fun handle(rs: ResultSet, index: Int): EventPage {
            while (rs.next()) page.add(store.events.readEvent(rs))
            return page
        }
    }
}
