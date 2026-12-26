package net.jasperfx.marten.events

import net.jasperfx.events.StreamAction
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.events.tags.TagValueCodec
import net.jasperfx.marten.events.schema.EventTables
import net.jasperfx.marten.events.schema.EventTagTables
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.StorageOperation
import net.jasperfx.weasel.UnitOfWork
import java.time.LocalDate
import java.util.TreeSet
import java.util.UUID

/** One tag type of a store and where its tags are kept. */
internal class EventTagType(@JvmField val registration: TagTypeRegistration, schema: Identifier) {
    @JvmField val table: DbObjectName = EventTagTables.tableName(schema, registration)
    @JvmField val parameter: Identifier = EventTagTables.parameterName(registration)
    /** The `value` column's type: SQL written by the store, one of six. */
    @JvmField val columnType: String = EventTagTables.columnType(registration)
    @JvmField val suffix: String = registration.tableSuffix()

    /** The text the append function casts to the column's type, or null for a tag that holds no value. */
    fun textOf(tag: Any): String? = registration.extractValue(tag)?.let(TagValueCodec::format)

    /** `t.value` as the text [TagValueCodec] gives it: Marten's `EventTagTable.ValueAsText`. A date never depends on the server's `DateStyle`. */
    fun appendValueAsText(builder: CommandBuilder): CommandBuilder =
        if (registration.simpleType() == LocalDate::class.java) builder.append("to_char(t.value, 'YYYY-MM-DD')") else builder.append("t.value::text")
}

/**
 * The event tags of a store with at least one tag type (#51): Marten 10.7.0's tag tables. Every tag type is in
 * [types], in the order of the append function's parameters.
 */
internal class EventTagStorage(@JvmField val storage: EventStorage, schema: Identifier, registrations: List<TagTypeRegistration>) {
    @JvmField val types: List<EventTagType> = registrations.map { EventTagType(it, schema) }
    @JvmField val versionsTable: DbObjectName = EventTables.name(schema, EventTagTables.VERSIONS)
    /** `nextval('<schema>.mt_dcb_tag_version_sequence')`, the sequence's name an escaped literal. */
    @JvmField val versionSequence: DbObjectName = EventTables.name(schema, EventTagTables.VERSION_SEQUENCE)
    @JvmField val scope: DcbConflictScope = storage.dcbConflictScope
    private val ordinals = HashMap<Class<*>, Int>().also { for (i in types.indices) it[types[i].registration.tagType()] = i }

    /** Where [tagType] is in [types], or -1 for a type the store does not know. */
    fun ordinalOf(tagType: Class<*>): Int = ordinals[tagType] ?: -1

    fun writes(): EventTagWrites = EventTagWrites(this)
}

/** A row of `mt_dcb_tag_version`: a tag value of one tenant, or one with the event type its events have. */
internal data class TagVersionKey(val tagTable: String, val value: String, val tenantId: String) : Comparable<TagVersionKey> {
    /**
     * The order every save locks the rows in, Marten's: by the UTF-16 units of the table and then of the value. Two
     * saves that share rows meet at the first one they share, so one waits for the other and neither deadlocks.
     */
    override fun compareTo(other: TagVersionKey): Int {
        var order = tagTable.compareTo(other.tagTable)
        if (order == 0) order = value.compareTo(other.value)
        return if (order == 0) tenantId.compareTo(other.tenantId) else order
    }
}

/**
 * What one save writes for the tags of its events, as Marten 10.7.0's `QuickEventAppender` divides it:
 *
 * - the first tag of each type of an event goes to the append function, one array per tag type;
 * - the others, and every tag of a stream whose events are inserted one by one (a start in the `Quick` mode), are
 *   inserted by the event's id once the event has its sequence;
 * - every distinct value moves its row of `mt_dcb_tag_version`, which a boundary that read it is checked by.
 *
 * All of it is in the save's one composite. A tag of a type the store does not know is left out, as in Marten; an
 * event is refused for one before it gets here ([StoreEventRegistry.buildEvent]).
 */
internal class EventTagWrites(private val tags: EventTagStorage) {
    private val streams = ArrayList<Pair<StreamAction, AppendEvents?>>()

    fun add(stream: StreamAction, append: AppendEvents?) { streams.add(stream to append) }

    fun queue(unitOfWork: UnitOfWork) {
        val versions = TreeSet<TagVersionKey>()
        for ((stream, append) in streams) {
            val byEventId = arrayOfNulls<InsertEventTags>(tags.types.size)
            val events = stream.events()
            for (i in events.indices) {
                val event = events[i]
                val eventTags = event.tags() ?: continue
                for (tag in eventTags) {
                    val ordinal = tags.ordinalOf(tag.tagType())
                    if (ordinal < 0) continue
                    val type = tags.types[ordinal]
                    val value = type.textOf(tag.value()) ?: continue
                    val first = append?.tagValues?.get(ordinal)
                    if (first != null && first.values[i] == null) first[i] = value
                    else if (first == null || first.values[i] != value) {
                        (byEventId[ordinal] ?: InsertEventTags(tags.storage, stream, type).also { byEventId[ordinal] = it }).add(value, event.id())
                    }
                    versions.add(TagVersionKey(type.suffix, value, stream.tenantId()))
                    if (tags.scope.recordsEventTypes) versions.add(TagVersionKey(type.suffix + ":" + event.eventTypeName(), value, stream.tenantId()))
                }
            }
            for (insert in byEventId) if (insert != null) unitOfWork.add(insert)
        }
        if (versions.isNotEmpty()) unitOfWork.add(MoveTagVersions(tags, versions.toList()))
    }
}

/**
 * Tags of one type on events of one stream, found by the events' ids: Marten's `InsertEventTagByEventIdOperation`,
 * with one statement for all of them where Marten sends one for each. The rows are the same.
 */
internal class InsertEventTags(private val storage: EventStorage, private val stream: StreamAction, private val type: EventTagType) :
    StorageOperation, EventOperation {
    private val values = ArrayList<String>()
    private val ids = ArrayList<UUID>()

    fun add(value: String, eventId: UUID) { values.add(value); ids.add(eventId) }

    override fun configureCommand(builder: CommandBuilder) {
        builder.append("insert into ").appendIdentifier(type.table)
        if (storage.conjoined) builder.append(" (value, tenant_id, seq_id)") else builder.append(" (value, seq_id)")
        builder.append(" select t.value::").append(type.columnType) // sql-gate: one of the store's six column types, never a value
        if (storage.conjoined) builder.append(", e.tenant_id")
        builder.append(", e.seq_id from unnest(").appendParameter(values.toTypedArray<String?>())
            .append("::varchar[], ").appendParameter(Array<String?>(ids.size) { ids[it].toString() })
            .append("::uuid[]) as t(value, id) inner join ").appendIdentifier(storage.eventsTable).append(" e on e.id = t.id where e.stream_id = ")
        if (storage.isGuid) builder.appendParameter(stream.id()) else builder.appendParameter(stream.key())
        if (storage.conjoined) builder.append(" and e.tenant_id = ").appendParameter(stream.tenantId())
        builder.append(" on conflict do nothing")
    }

    override fun toString(): String = "Tag ${values.size} events of stream ${storage.identityOf(stream)} in ${type.table}"
}

/**
 * Marten's `DcbTagVersionBumpOperation`: a new version for every tag value the save's events carry. The rows are
 * locked in the order of [keys], which is sorted ([TagVersionKey.compareTo]).
 */
internal class MoveTagVersions(private val tags: EventTagStorage, private val keys: List<TagVersionKey>) : StorageOperation, EventOperation {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("insert into ").appendIdentifier(tags.versionsTable).append(" as v (tag_table, tag_value, tenant_id, version) select k.tag_table, k.tag_value, k.tenant_id, nextval(")
            .appendEscapedLiteral(tags.versionSequence.sql).append("::regclass) from unnest(")
            .appendParameter(Array<String?>(keys.size) { keys[it].tagTable }).append("::varchar[], ")
            .appendParameter(Array<String?>(keys.size) { keys[it].value }).append("::text[], ")
            .appendParameter(Array<String?>(keys.size) { keys[it].tenantId })
            .append("::varchar[]) with ordinality as k(tag_table, tag_value, tenant_id, position) order by k.position " +
                "on conflict (tag_table, tag_value, tenant_id) do update set version = excluded.version")
    }

    override fun toString(): String = "Move the versions of ${keys.size} tag values"
}
