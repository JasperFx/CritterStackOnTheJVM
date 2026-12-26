package net.jasperfx.marten.events.schema

import net.jasperfx.events.EventAppendMode
import net.jasperfx.events.TenancyStyle
import net.jasperfx.events.tags.TagTypeRegistration
import net.jasperfx.marten.EventStoreOptions
import net.jasperfx.marten.storage.DeadLetterEventFeature
import net.jasperfx.marten.storage.SqlHoles
import net.jasperfx.marten.storage.SqlResources
import net.jasperfx.marten.storage.SystemFunction
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.Sequence
import net.jasperfx.weasel.functions.Function
import net.jasperfx.weasel.migrations.FeatureSchemaBase
import net.jasperfx.weasel.schema.Migrator
import net.jasperfx.weasel.schema.SchemaObject
import net.jasperfx.weasel.tables.Table

/**
 * The event store's functions whose text depends on the store's settings: Marten's `QuickAppendEventFunction` and
 * `ArchiveStreamFunction`, from the templates of Marten 10.6.0 with the holes filled as Marten fills them for the
 * settings the JVM store has. A .NET store sharing the database must have the settings that shape the function too
 * (see [QuickAppendSignature]):
 * - the append mode: under `QuickWithServerTimestamps` the function takes a `timestamps` array, and under `Quick`
 *   it takes none and stamps each event with `now()`;
 * - `UseExclusiveLockOnConcurrentAppends`: the stream row is locked `for update`, and `for no key update` without;
 * - `EnableBigIntEvents` is on, and not a setting here: `expected_version bigint`, returning `bigint[]`.
 */
internal object EventFunctions {
    const val QUICK_APPEND: String = "mt_quick_append_events"
    const val ARCHIVE_STREAM: String = "mt_archive_stream"
    const val UNARCHIVE_STREAM: String = "mt_unarchive_stream"
    const val MARK_PROGRESSION: String = "mt_mark_event_progression"
    const val MARK_PROGRESSION_WITH_SKIP: String = "mt_mark_progression_with_skip"

    /** Marten's `QuickAppendEventFunction`. */
    fun quickAppend(schema: Identifier, events: EventStoreOptions, tagTypes: List<TagTypeRegistration>): Function {
        val conjoined = events.tenancyStyle == TenancyStyle.CONJOINED
        val metadata = events.metadata
        val columns = StringBuilder()
        val parameters = StringBuilder()
        val values = StringBuilder()
        // The argument types, for the drop statement: a default (`expected_version … DEFAULT NULL`) cannot be parsed
        // back out of the body
        val types = StringBuilder(EventTables.streamIdType(events)).append(", varchar, varchar, uuid[], varchar[], varchar[], jsonb[], bytea[]")
        // Marten's order: causation, correlation, headers, user name
        if (metadata.causationIdEnabled) {
            columns.append(", causation_id"); parameters.append(", causation_ids varchar[]"); values.append(", causation_ids[index]")
            types.append(", varchar[]")
        }
        if (metadata.correlationIdEnabled) {
            columns.append(", correlation_id"); parameters.append(", correlation_ids varchar[]"); values.append(", correlation_ids[index]")
            types.append(", varchar[]")
        }
        if (metadata.headersEnabled) {
            columns.append(", headers"); parameters.append(", headers jsonb[]"); values.append(", headers[index]")
            types.append(", jsonb[]")
        }
        if (metadata.userNameEnabled) {
            columns.append(", user_name"); parameters.append(", user_names varchar[]"); values.append(", user_names[index]")
            types.append(", varchar[]")
        }
        // Marten: `now()` unless the mode sends the timestamps (marten#6418: bare now(), which keeps its offset)
        val serverTimestamps = events.appendMode == EventAppendMode.QUICK_WITH_SERVER_TIMESTAMPS
        if (serverTimestamps) {
            parameters.append(", timestamps timestamp with time zone[]")
            types.append(", timestamp with time zone[]")
        }
        // the first tag of each type on each event, one array per tag type in the order of registration
        val tagParameters = StringBuilder()
        val tagInserts = StringBuilder()
        for (tag in tagTypes) {
            val parameter = EventTagTables.parameterName(tag).sql
            val table = EventTagTables.tableName(schema, tag).sql
            val type = EventTagTables.columnType(tag)
            tagParameters.append(", ").append(parameter).append(" varchar[]")
            types.append(", varchar[]")
            tagInserts.append("\n\t\tIF ").append(parameter).append("[index] IS NOT NULL THEN\n\t\t\tINSERT INTO ").append(table)
                .append(if (conjoined) " (value, tenant_id, seq_id) VALUES (" else " (value, seq_id) VALUES (")
                .append(parameter).append("[index]::").append(type).append(if (conjoined) ", tenantid, seq" else ", seq")
                .append(") ON CONFLICT DO NOTHING;\n\t\tEND IF;")
        }
        types.append(", bigint")

        val holes = SqlHoles()
        val sequence = holes.nameLiteral(EventTables.name(schema, EventTables.EVENT_SEQUENCE))
        holes.identifier("databaseSchema", schema)
            .code("streamIdType", EventTables.streamIdType(events))
            .code("metadataParameters", parameters.toString())
            .code("metadataColumns", columns.toString())
            .code("metadataValues", values.toString())
            .code("timestampValue", if (serverTimestamps) "timestamps[index]" else "now()")
            .code("intType", "bigint")
            .code("returnType", "bigint[]")
            .code("expectedVersionParameter", ", expected_version bigint DEFAULT NULL::bigint")
            .code("streamLock", if (events.useExclusiveLockOnConcurrentAppends) "for update" else "for no key update")
            .code("streamsWhere", if (conjoined) "id = stream AND tenant_id = tenantid" else "id = stream")
            .code("sequencePickPerEvent", "        seq := nextval($sequence);") // sql-gate: the sequence's name, escaped as a literal by SqlHoles.nameLiteral
            // Not ported yet: per-tenant sequences, strict stream identity
            .code("sequenceDecl", "").code("sequenceResolveUpFront", "").code("identityClaim", "")
            .code("tagParameters", tagParameters.toString()).code("tagInserts", tagInserts.toString())
            // the hstore tag storage's two, which the JVM store does not have
            .code("tagColumn", "").code("tagValue", "")
        val body = SqlResources.render(SqlResources.load(QUICK_APPEND), holes)
        val identifier = DbObjectName(schema, Identifier.of(QUICK_APPEND))
        return Function(identifier, body, listOf(SystemFunction.dropStatement(identifier, types.toString())))
    }

    /** Marten's `ArchiveStreamFunction`, without archived-stream partitioning: `mt_archive_stream`, or its reverse. */
    fun archiveStream(schema: Identifier, events: EventStoreOptions, unarchive: Boolean): Function {
        val conjoined = events.tenancyStyle == TenancyStyle.CONJOINED
        val streamId = "streamid " + EventTables.streamIdType(events)
        val holes = SqlHoles().identifier("databaseSchema", schema)
            .code("argList", if (conjoined) "$streamId, tenantid varchar" else streamId)
            .code("tenantWhere", if (conjoined) " and tenant_id = tenantid" else "")
        val identifier = DbObjectName(schema, Identifier.of(if (unarchive) UNARCHIVE_STREAM else ARCHIVE_STREAM))
        val types = if (conjoined) EventTables.streamIdType(events) + ", varchar" else EventTables.streamIdType(events)
        val body = SqlResources.render(SqlResources.load(identifier.name.value), holes)
        return Function(identifier, body, listOf(SystemFunction.dropStatement(identifier, types)))
    }
}

/**
 * Marten's `EventGraph` as a feature (`eventstore`): every object a Marten 10 store creates for an event store, in
 * Marten's order. The daemon's tables and the progression functions are always created, as in Marten, so two stores
 * over one schema never disagree about them (marten#5309, #5765), whether or not this store runs a daemon.
 *
 * The tables of the event tags ([EventTagTables], #51) come last.
 *
 * What the projections bring ([net.jasperfx.marten.events.ProjectionSchemaSource], #50) comes after the append function, in the order the
 * projections were registered, whatever their lifecycle.
 *
 * Marten's `EventSequenceOwnershipRelease` is not here: it releases an `mt_events_sequence` an older Marten made
 * `OWNED BY mt_events.seq_id`, which a store on the JVM never did.
 */
internal class EventStoreFeature(
    schema: Identifier, events: EventStoreOptions, tagTypes: List<TagTypeRegistration>, projections: List<SchemaObject>, migrator: Migrator,
) : FeatureSchemaBase("eventstore", migrator) {
    private val all: List<SchemaObject> = listOf(
        ignoring(events, EventTables.streams(schema, events)),
        ignoring(events, EventTables.events(schema, events)),
        // Deliberately not OWNED BY mt_events.seq_id (marten#5812): a rebuild of mt_events would drop it
        Sequence(EventTables.name(schema, EventTables.EVENT_SEQUENCE)),
        ignoring(events, EventTables.progression(schema)),
        ignoring(events, EventTables.projectionFloors(schema)),
        ignoring(events, EventTables.rangeMarks(schema)),
        ignoring(events, EventTables.rebuildPlan(schema)),
        ignoring(events, EventTables.rebuildQueue(schema)),
        ignoring(events, EventTables.parkedIdentities(schema)),
        SystemFunction.of(schema, EventFunctions.MARK_PROGRESSION, "varchar, bigint"),
        EventFunctions.archiveStream(schema, events, unarchive = false),
        EventFunctions.archiveStream(schema, events, unarchive = true),
        EventFunctions.quickAppend(schema, events, tagTypes),
    ) + projections + listOf(
        EventTables.highWaterSkips(schema),
        EventTables.lateEvents(schema),
        SystemFunction.of(schema, EventFunctions.MARK_PROGRESSION_WITH_SKIP, "varchar, bigint, bigint"),
    ) + EventTagTables.schemaObjects(schema, events, tagTypes)

    override fun schemaObjects(): Iterable<SchemaObject> = all

    private companion object {
        /**
         * Marten's `Events.IgnoredIndexes`, on the tables Marten 10.7.0 hands them to: the streams and events tables
         * and the daemon's progression, floor, range mark, rebuild plan, rebuild queue and parked identity tables.
         */
        fun ignoring(events: EventStoreOptions, table: Table): Table {
            // added to the set as Marten adds to the list, with no check against the table's own indexes
            table.ignoredIndexes.addAll(events.ignoredIndexes)
            return table
        }
    }

    /** Marten's `EventGraph.DependentTypes`: the dead letter event's table comes first. */
    override fun dependentTypes(): List<Class<*>> = listOf(DeadLetterEventFeature::class.java)
}
