package net.jasperfx.marten.events

import java.sql.SQLException
import net.jasperfx.events.EventEnvelope
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.events.tags.TagValuePage
import net.jasperfx.events.tags.TagValueQuery
import net.jasperfx.events.tags.TagValueSummary
import net.jasperfx.marten.storage.MartenDatabase
import net.jasperfx.weasel.CommandBuilder

/**
 * One page of the values of a tag type: Marten 10.7.0's `MartenDatabase.FetchTagValuesAsync` over the tag tables. The
 * tag table's key starts with the value, so a page is a range of that index in the column's own order (`uuid`, number,
 * `date` or text), joined to `mt_events` to leave archived events out.
 */
internal class TagValueListing(private val storage: EventStorage, private val query: TagValueQuery) {
    private val type: EventTagType = storage.tags?.types.orEmpty().let { types ->
        val registration = TagTypeRegistration.requireByTagName(types.map { it.registration }, query.tagName())
        types.first { it.registration === registration }
    }

    fun read(database: MartenDatabase, timeoutSeconds: Int): TagValuePage {
        database.ensureStorage(EventEnvelope::class.java)
        val builder = CommandBuilder()
        append(builder)
        val values = ArrayList<TagValueSummary>()
        try {
            database.createConnection().use { conn ->
                conn.prepareStatement(builder.compose(null)).use { ps ->
                    ps.queryTimeout = timeoutSeconds
                    builder.bind(ps)
                    ps.executeQuery().use { rs ->
                        while (rs.next()) values.add(TagValueSummary(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)))
                    }
                }
            }
        } catch (e: SQLException) {
            // No event tables, no tagged events: as Marten answers it
            if (e.sqlState == UNDEFINED_TABLE) return TagValuePage.empty() else throw e
        }
        // One row more than the page is read, so that a full last page is known to be the last
        if (values.size <= query.pageSize()) return TagValuePage(values, null)
        values.removeLast()
        return TagValuePage(values, values.last().value())
    }

    private fun append(builder: CommandBuilder) {
        builder.append("select ")
        type.appendValueAsText(builder).append(", count(*), min(t.seq_id), max(t.seq_id) from ").appendIdentifier(type.table)
            .append(" t join ").appendIdentifier(storage.eventsTable).append(" e on e.seq_id = t.seq_id")
        if (storage.conjoined) builder.append(" and e.tenant_id = t.tenant_id")
        builder.append(" where e.is_archived = false")
        if (storage.conjoined) query.tenantId()?.let { builder.append(" and t.tenant_id = ").appendParameter(it) }
        // By the stored value in the column's own type, so that the page is a range of the key
        query.after()?.let { builder.append(" and t.value > ").appendParameter(it).append("::").append(type.columnType) } // sql-gate: one of the store's six column types, never a value
        query.prefix()?.takeIf { it.isNotEmpty() }?.let { prefix ->
            builder.append(" and starts_with(lower(")
            type.appendValueAsText(builder).append("), lower(").appendParameter(prefix).append("))")
        }
        builder.append(" group by t.value order by t.value limit ").appendParameter(query.pageSize() + 1L)
    }

    private companion object {
        const val UNDEFINED_TABLE = "42P01"
    }
}
