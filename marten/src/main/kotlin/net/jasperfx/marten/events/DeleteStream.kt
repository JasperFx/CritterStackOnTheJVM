package net.jasperfx.marten.events

import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.marten.events.schema.EventTables
import net.jasperfx.marten.events.schema.EventTagTables
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier

/**
 * The statements that delete one stream with its events and their tags: Marten 10.7.0's `DeleteStreamOperation`.
 *
 * On a store with tag types there are two. The first locks the stream's row and then the version row of every tag
 * value the stream's events carry, in the order every save locks them, and moves each: a boundary that read one of
 * the events has to conflict, since what it decided on is gone. The second deletes the tags, the events and the
 * stream, and the version rows of the values no other stream carries.
 */
internal class DeleteStream(
    schema: Identifier,
    private val conjoined: Boolean,
    tagTypes: List<TagTypeRegistration>,
    private val appendStreamId: (CommandBuilder) -> Unit,
) {
    private val streams: DbObjectName = EventTables.name(schema, EventTables.STREAMS)
    private val events: DbObjectName = EventTables.name(schema, EventTables.EVENTS)
    private val versions: DbObjectName = EventTables.name(schema, EventTagTables.VERSIONS)
    private val versionSequence: DbObjectName = EventTables.name(schema, EventTagTables.VERSION_SEQUENCE)
    private val types: List<EventTagType> = tagTypes.map { EventTagType(it, schema) }

    /** Written into [builder] as one or two commands, for the stream of [tenantId] under conjoined tenancy. */
    fun appendTo(builder: CommandBuilder, tenantId: String) {
        if (types.isNotEmpty()) {
            appendMoveVersions(builder, tenantId)
            builder.startNewCommand()
        }
        builder.append("with ")
        for (i in types.indices) {
            builder.append("tag").append(i).append(" as (delete from ").appendIdentifier(types[i].table) // sql-gate: a counter
                .append(" t where t.seq_id in (select e.seq_id from ").appendIdentifier(events).append(" e where e.stream_id = ")
            appendStreamId(builder)
            tenant(builder, "e", tenantId)
            builder.append(")")
            tenant(builder, "t", tenantId)
            builder.append("), ")
        }
        builder.append("doomed_events as (delete from ").appendIdentifier(events).append(" e where e.stream_id = ")
        appendStreamId(builder)
        tenant(builder, "e", tenantId)
        builder.append(")")
        for (i in types.indices) appendEraseVersions(builder, i, tenantId)
        builder.append(" delete from ").appendIdentifier(streams).append(" s where s.id = ")
        appendStreamId(builder)
        tenant(builder, "s", tenantId)
    }

    private fun appendMoveVersions(builder: CommandBuilder, tenantId: String) {
        builder.append("with stream_row as (select 1 from ").appendIdentifier(streams).append(" s where s.id = ")
        appendStreamId(builder)
        tenant(builder, "s", tenantId)
        builder.append(" for update), stream_tags as (")
        for (i in types.indices) {
            if (i > 0) builder.append(" union all ")
            // The key and the text alone: the values of two tag types have no common type
            appendKeys(builder.append("select y.k, y.v from ("), types[i], tenantId)
            builder.append(") y")
        }
        builder.append("), locked as (select r.tag_table, r.tag_value, r.tenant_id from ").appendIdentifier(versions)
            .append(" r where exists (select 1 from stream_row)")
        tenant(builder, "r", tenantId)
        builder.append(" and (r.tag_table, r.tag_value) in (select k, v from stream_tags) order by r.tag_table collate \"C\", " +
            "r.tag_value collate \"C\", r.tenant_id collate \"C\" for update) update ").appendIdentifier(versions)
            .append(" r set version = nextval(").appendEscapedLiteral(versionSequence.sql)
            .append("::regclass) from locked l where r.tag_table = l.tag_table and r.tag_value = l.tag_value and r.tenant_id = l.tenant_id")
    }

    /** The version rows of the stream's values of one tag type: the value's own (`type` is null) and one for each event type. */
    private fun appendKeys(builder: CommandBuilder, type: EventTagType, tenantId: String) {
        builder.append("select distinct x.k, x.v, x.raw, x.type from (select ").appendEscapedLiteral(type.suffix).append(" as k, ")
        type.appendValueAsText(builder).append(" as v, t.value as raw, null::varchar as type")
        appendStreamTags(builder, type, tenantId)
        builder.append(" union all select ").appendEscapedLiteral(type.suffix + ":").append(" || e.type, ")
        type.appendValueAsText(builder).append(", t.value, e.type")
        appendStreamTags(builder, type, tenantId)
        builder.append(") x")
    }

    private fun appendStreamTags(builder: CommandBuilder, type: EventTagType, tenantId: String) {
        builder.append(" from ").appendIdentifier(type.table).append(" t join ").appendIdentifier(events).append(" e on e.seq_id = t.seq_id")
        if (conjoined) builder.append(" and e.tenant_id = t.tenant_id")
        builder.append(" where e.stream_id = ")
        appendStreamId(builder)
        tenant(builder, "e", tenantId)
    }

    private fun appendEraseVersions(builder: CommandBuilder, index: Int, tenantId: String) {
        val type = types[index]
        builder.append(", dcb_erase").append(index).append(" as (delete from ").appendIdentifier(versions).append(" r using (") // sql-gate: a counter
        appendKeys(builder, type, tenantId)
        builder.append(") s where r.tag_table = s.k and r.tag_value = s.v")
        tenant(builder, "r", tenantId)
        builder.append(" and not exists (select 1 from ").appendIdentifier(type.table).append(" c join ").appendIdentifier(events).append(" o on o.seq_id = c.seq_id")
        if (conjoined) builder.append(" and o.tenant_id = c.tenant_id")
        builder.append(" where c.value = s.raw and (s.type is null or o.type = s.type) and o.stream_id <> ")
        appendStreamId(builder)
        tenant(builder, "o", tenantId)
        builder.append("))")
    }

    private fun tenant(builder: CommandBuilder, alias: String, tenantId: String) {
        if (conjoined) builder.append(" and ").append(alias).append(".tenant_id = ").appendParameter(tenantId) // sql-gate: an alias written in this class
    }
}
