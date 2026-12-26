package net.jasperfx.marten.events

import net.jasperfx.events.Event
import net.jasperfx.events.EventTag
import net.jasperfx.events.tags.EventTagQuery
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.events.tags.TagValueCodec
import net.jasperfx.weasel.CommandBuilder
import net.jasperfx.weasel.QueryHandler
import java.sql.ResultSet

/** One condition of an [EventTagQuery] against a store: the tag's table, the text of its value and the event type's alias. */
internal class TagCondition(
    @JvmField val type: EventTagType,
    @JvmField val value: String,
    @JvmField val eventTypeName: String?,
    /** The tag as the caller gave it. */
    @JvmField val tag: EventTag,
) {
    /** The version row that tells of an event this condition selects: of its event type alone where the store checks those. */
    fun versionKey(scope: DcbConflictScope, tenantId: String): TagVersionKey =
        TagVersionKey.of(type, value, if (scope == DcbConflictScope.TAG_VALUE_AND_EVENT_TYPE) eventTypeName else null, tenantId)
}

/**
 * An [EventTagQuery] resolved against a store, as it was when the call was made: Marten's `TagTablesDcbQueryFragment`.
 *
 * Each condition is one probe of its tag table's key, and the probes are combined on the sequence. An event that
 * meets several conditions is one row, and PostgreSQL drives every probe from an index (marten#5897).
 */
internal class TagConditions private constructor(
    private val storage: EventStorage,
    @JvmField val query: EventTagQuery,
    @JvmField val conditions: List<TagCondition>,
) {
    constructor(storage: EventStorage, query: EventTagQuery) : this(storage, query, resolve(storage, query))

    /**
     * The conditions whose version row is in [rows], or null when there is none. Where a row stands for every event of
     * its tag, an event of any type can have moved it, so the condition is left without its event type.
     */
    fun moved(scope: DcbConflictScope, tenantId: String, rows: Set<TagVersionKey>): TagConditions? {
        val typed = scope == DcbConflictScope.TAG_VALUE_AND_EVENT_TYPE
        val moved = conditions.filter { it.versionKey(scope, tenantId) in rows }
            .map { if (typed) it else TagCondition(it.type, it.value, null, it.tag) }
        return if (moved.isEmpty()) null else TagConditions(storage, query, moved)
    }

    /** Each tag asked for, once. */
    fun tags(): List<EventTag> = conditions.map { it.tag }.distinct()

    private companion object {
        fun resolve(storage: EventStorage, query: EventTagQuery): List<TagCondition> {
            require(query.conditions().isNotEmpty()) { "EventTagQuery must have at least one condition." }
            return query.conditions().map { condition ->
                val type = storage.tagTypeOf(condition.tagType())
                val value = requireNotNull(type.textOf(condition.tagValue())) { "The tag query names a ${condition.tagType().name} that holds no value." }
                val eventTypeName = condition.eventType()?.let { storage.registry.eventMappingFor(it).eventTypeName() }
                TagCondition(type, value, eventTypeName, EventTag(condition.tagType(), condition.tagValue()))
            }
        }
    }

    /** `<alias>.seq_id in (…)`, of [tenantId]'s events under conjoined tenancy. */
    fun appendTo(builder: CommandBuilder, alias: String, tenantId: String): CommandBuilder {
        builder.append(alias).append(".seq_id in (") // sql-gate: an alias written in this package
        for (i in conditions.indices) {
            val condition = conditions[i]
            if (i > 0) builder.append(" union all ")
            builder.append("select t.seq_id from ").appendIdentifier(condition.type.table).append(" t")
            if (condition.eventTypeName != null) {
                builder.append(" join ").appendIdentifier(storage.eventsTable).append(" x on x.seq_id = t.seq_id")
                if (storage.conjoined) builder.append(" and x.tenant_id = t.tenant_id")
            }
            builder.append(" where t.value = ").appendParameter(condition.value).append("::").append(condition.type.columnType) // sql-gate: one of the store's six column types, never a value
            if (condition.eventTypeName != null) builder.append(" and x.type = ").appendParameter(condition.eventTypeName)
            if (storage.conjoined) builder.append(" and t.tenant_id = ").appendParameter(tenantId)
        }
        return builder.append(")")
    }
}

/**
 * The names and texts of `EventQuery.tagValues` resolved against a store: Marten's `buildTagValuesFilter`. An event
 * matches all of them, by the text of each value whatever its case.
 */
internal class TagTexts(private val storage: EventStorage, tagValues: Map<String, String>) {
    private val values: List<Pair<EventTagType, String>> = tagValues.map { (name, value) ->
        storage.tagTypeOf(TagTypeRegistration.requireByTagName(storage.registry.tagTypes(), name).tagType()) to value
    }

    fun appendTo(builder: CommandBuilder, tenantId: String) {
        for ((type, value) in values) {
            builder.append(" and d.seq_id in (select t.seq_id from ").appendIdentifier(type.table).append(" t where lower(")
            type.appendValueAsText(builder).append(") = lower(").appendParameter(value).append("::text)")
            if (storage.conjoined) builder.append(" and t.tenant_id = ").appendParameter(tenantId)
            builder.append(")")
        }
    }
}

/**
 * The tags of an event as columns of the event read: one per tag type, after the event's own columns, each the texts
 * of the event's values of that type from the index on the tag table's sequence. Marten reads them with one more query
 * for the page (`EventTagHydrator`); the tags are the same.
 */
internal class EventTagColumns(private val storage: EventStorage) {
    private val types: List<EventTagType> = storage.tags?.types ?: emptyList()

    /** Written after [EventStorage.appendEventColumns], from `mt_events as d`. */
    fun appendTo(builder: CommandBuilder) {
        for (type in types) {
            builder.append(", (select array_agg(")
            type.appendValueAsText(builder).append(" order by t.value) from ").appendIdentifier(type.table).append(" t where t.seq_id = d.seq_id")
            if (storage.conjoined) builder.append(" and t.tenant_id = d.tenant_id")
            builder.append(")")
        }
    }

    /** Put exactly the stored tags on [event], and an empty list when it has none: null says that nobody read them. */
    fun read(rs: ResultSet, event: Event<*>) {
        var read: ArrayList<EventTag>? = null
        for (i in types.indices) {
            val texts = rs.getArray(EventStorage.EVENT_COLUMN_COUNT + 1 + i) ?: continue
            val registration = types[i].registration
            for (text in texts.array as Array<*>) {
                val value = TagValueCodec.parse(text as String, registration.simpleType())
                (read ?: ArrayList<EventTag>().also { read = it }).add(EventTag(registration.tagType(), registration.wrap(value)))
            }
        }
        event.replaceTags(read ?: emptyList<EventTag>())
    }
}

/**
 * The events that meet a condition of a tag query, whatever stream they are in, by sequence: Marten's
 * `QueryByTagsHandler`. Archived and skipped events are left out. With [includeTags] each carries all of its tags.
 */
internal class EventsByTags(
    private val storage: EventStorage,
    private val conditions: TagConditions,
    private val tenantId: String,
    includeTags: Boolean,
) : QueryHandler<List<Event<*>>> {
    private val tagColumns: EventTagColumns? = if (includeTags) EventTagColumns(storage) else null

    override fun configureCommand(builder: CommandBuilder) {
        storage.appendEventColumns(builder.append("select "))
        tagColumns?.appendTo(builder)
        builder.append(" from ").appendIdentifier(storage.eventsTable).append(" as d where ")
        storage.appendTaggedEvents(builder, conditions, tenantId).append(" order by d.seq_id")
    }

    override fun handle(rs: ResultSet, index: Int): List<Event<*>> {
        val events = ArrayList<Event<*>>()
        while (rs.next()) events.add(storage.readEvent(rs).also { tagColumns?.read(rs, it) })
        return events
    }
}

/**
 * Whether any event meets a condition of a tag query: Marten's `EventsExistByTagsHandler`. The same events
 * [EventsByTags] reads: Marten 10.7.0 joins the tables of every tag type the query names, so with conditions over two
 * types it finds only an event that carries a tag of both.
 */
internal class TaggedEventsExist(
    private val storage: EventStorage,
    private val conditions: TagConditions,
    private val tenantId: String,
) : QueryHandler<Boolean> {
    override fun configureCommand(builder: CommandBuilder) {
        builder.append("select exists (select 1 from ").appendIdentifier(storage.eventsTable).append(" as d where ")
        storage.appendTaggedEvents(builder, conditions, tenantId).append(")")
    }

    override fun handle(rs: ResultSet, index: Int): Boolean = rs.next() && rs.getBoolean(1)
}
