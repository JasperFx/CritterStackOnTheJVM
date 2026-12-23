package net.jasperfx.marten.events.schema

import net.jasperfx.events.StorageConstants
import net.jasperfx.events.StreamIdentity
import net.jasperfx.events.TenancyStyle
import net.jasperfx.marten.EventStoreOptions
import net.jasperfx.weasel.DbObjectName
import net.jasperfx.weasel.Identifier
import net.jasperfx.weasel.schema.CascadeAction
import net.jasperfx.weasel.tables.ForeignKey
import net.jasperfx.weasel.tables.IndexDefinition
import net.jasperfx.weasel.tables.Table

/**
 * The event store's tables, each laid out as the Marten 10 class of the same name lays it out: the same names, column
 * order, types, nullability, defaults, keys and indexes. Ported from Marten's `Events/Schema` at 10.6.0; the interop
 * harness (#24) compares them with what a .NET store creates.
 *
 * Not ported yet, because the feature behind each is not: archived-stream partitioning, per-tenant partitioning, the
 * `hstore` tag column, tag tables, natural key tables, slice index tables and the strict stream identity table.
 */
internal object EventTables {
    const val STREAMS: String = "mt_streams"
    const val EVENTS: String = "mt_events"
    const val EVENT_SEQUENCE: String = "mt_events_sequence"
    const val PROGRESSION: String = "mt_event_progression"
    const val PROJECTION_FLOORS: String = "mt_event_projection_floors"
    const val RANGE_MARKS: String = "mt_event_range_marks"
    const val REBUILD_PLAN: String = "mt_rebuild_plan"
    const val REBUILD_QUEUE: String = "mt_rebuild_queue"
    const val PARKED_IDENTITIES: String = "mt_parked_identities"
    const val HIGH_WATER_SKIPS: String = "mt_high_water_skips"
    const val LATE_EVENTS: String = "mt_high_water_late_events"

    private const val TIMESTAMPTZ = "timestamp with time zone"
    private const val TRANSACTION_TIMESTAMP = "(transaction_timestamp())"

    fun name(schema: Identifier, table: String): DbObjectName = DbObjectName(schema, Identifier.of(table))

    /** `uuid` or `varchar`: Marten's `EventGraph.GetStreamIdDBType`. */
    fun streamIdType(events: EventStoreOptions): String = if (events.streamIdentity == StreamIdentity.AS_GUID) "uuid" else "varchar"

    /** Marten's `TenantIdColumn`: `tenant_id varchar DEFAULT '*DEFAULT*'`. */
    private fun Table.addTenantId(): Table.ColumnExpression =
        addColumn("tenant_id", "varchar").defaultValueByString(StorageConstants.DEFAULT_TENANT_ID)

    /** Marten's `IsArchivedColumn`. */
    private fun Table.addIsArchived(): Table.ColumnExpression = addColumn("is_archived", "bool").defaultValueByExpression("FALSE")

    /** Marten's `StreamsTable`. Under conjoined tenancy `tenant_id` leads the primary key (marten#2430). */
    fun streams(schema: Identifier, events: EventStoreOptions): Table {
        val conjoined = events.tenancyStyle == TenancyStyle.CONJOINED
        val table = Table(name(schema, STREAMS))
        if (conjoined) table.addTenantId().asPrimaryKey()
        table.addColumn("id", streamIdType(events)).asPrimaryKey()
        table.addColumn("type", "varchar").allowNulls()
        table.addColumn("version", "bigint").allowNulls()
        table.addColumn("timestamp", "timestamptz").notNull().defaultValueByExpression("(now())")
        table.addColumn("created", "timestamptz").notNull().defaultValueByExpression("(now())")
        if (!conjoined) table.addTenantId()
        table.addColumn("compacted_version", "bigint").notNull().defaultValueByExpression("0")
        table.addIsArchived()
        return table
    }

    /**
     * Marten's `EventsTable` as the database must be shaped (`forSchema`): the four metadata columns and
     * `is_skipped` are always there, whatever the flags say, so two stores on one schema that differ in those flags
     * never drop each other's columns (marten#5765).
     */
    fun events(schema: Identifier, events: EventStoreOptions): Table {
        val table = Table(name(schema, EVENTS))
        table.addColumn("seq_id", "bigint").asPrimaryKey()
        table.addColumn("id", "uuid").notNull()
        table.addColumn("stream_id", streamIdType(events))
        table.addColumn("version", "bigint").notNull()
        table.addColumn("data", "jsonb").notNull()
        table.addColumn("bdata", "bytea").allowNulls()
        table.addColumn("type", "varchar(500)").notNull()
        table.addColumn("timestamp", "timestamptz").notNull().defaultValueByString("(now())")
        table.addTenantId()
        table.addColumn("mt_dotnet_type", "varchar").allowNulls()
        table.addColumn("correlation_id", "varchar").allowNulls()
        table.addColumn("causation_id", "varchar").allowNulls()
        table.addColumn("headers", "jsonb").allowNulls()
        table.addColumn("user_name", "varchar").allowNulls()
        table.addColumn("is_skipped", "boolean").defaultValueByExpression("FALSE")

        val streamsTable = name(schema, STREAMS)
        if (events.tenancyStyle == TenancyStyle.CONJOINED) {
            table.foreignKeys.add(ForeignKey("fkey_mt_events_stream_id_tenant_id").also {
                it.columnNames = listOf("tenant_id", "stream_id")
                it.linkedNames = listOf("tenant_id", "id")
                it.linkedTable = streamsTable
            })
            table.indexes.add(IndexDefinition("pk_mt_events_stream_and_version").also {
                it.isUnique = true
                it.columns = listOf("tenant_id", "stream_id", "version")
            })
        } else {
            table.foreignKeys.add(ForeignKey("fkey_mt_events_stream_id").also {
                it.columnNames = listOf("stream_id")
                it.linkedNames = listOf("id")
                it.linkedTable = streamsTable
                it.onDelete = CascadeAction.CASCADE
            })
            table.indexes.add(IndexDefinition("pk_mt_events_stream_and_version").also {
                it.isUnique = true
                it.columns = listOf("stream_id", "version")
            })
        }

        if (events.enableUniqueIndexOnEventId) {
            table.indexes.add(IndexDefinition("idx_mt_events_event_id").also {
                it.isUnique = true
                it.columns = listOf("id")
            })
        }
        if (events.enableEventTypeIndex) {
            table.indexes.add(IndexDefinition("idx_mt_events_event_type_seq_id").also { it.columns = listOf("type", "seq_id") })
        }

        table.addIsArchived()
        return table
    }

    /** Marten's `EventProgressionTable`. */
    fun progression(schema: Identifier): Table {
        val table = Table(name(schema, PROGRESSION))
        table.addColumn("name", "varchar").asPrimaryKey()
        table.addColumn("last_seq_id", "bigint").allowNulls()
        table.addColumn("last_updated", TIMESTAMPTZ).defaultValueByExpression(TRANSACTION_TIMESTAMP)
        table.addColumn("mode", "varchar").defaultValueByString("none")
        table.addColumn("rebuild_threshold", "bigint").defaultValueByExpression("0")
        table.addColumn("assigned_node", "bigint").defaultValueByExpression("0")
        table.addColumn("heartbeat", TIMESTAMPTZ).allowNulls()
        table.addColumn("agent_status", "varchar(20)").allowNulls()
        table.addColumn("pause_reason", "text").allowNulls()
        table.addColumn("running_on_node", "integer").allowNulls()
        table.addColumn("warning_behind_threshold", "bigint").allowNulls()
        table.addColumn("critical_behind_threshold", "bigint").allowNulls()
        table.addColumn("failure_category", "varchar(50)").allowNulls()
        table.addColumn("failure_event_sequence", "bigint").allowNulls()
        table.addColumn("failure_event_type", "varchar(500)").allowNulls()
        table.addColumn("failure_event_tenant_id", "varchar(500)").allowNulls()
        table.addColumn("parked_count", "integer").allowNulls()
        table.primaryKeyName = "pk_mt_event_progression"
        return table
    }

    /** Marten's `ProjectionFloorTable`. */
    fun projectionFloors(schema: Identifier): Table {
        val table = Table(name(schema, PROJECTION_FLOORS))
        table.addColumn("name", "varchar").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey()
        table.addColumn("floor", "bigint").notNull()
        table.addColumn("last_updated", TIMESTAMPTZ).defaultValueByExpression(TRANSACTION_TIMESTAMP)
        return table
    }

    /** Marten's `EventRangeMarkTable`. */
    fun rangeMarks(schema: Identifier): Table {
        val table = Table(name(schema, RANGE_MARKS))
        table.addColumn("name", "varchar").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").asPrimaryKey()
        table.addColumn("mark", "bigint").notNull()
        table.addColumn("last_updated", TIMESTAMPTZ).defaultValueByExpression(TRANSACTION_TIMESTAMP)
        return table
    }

    /** Marten's `RebuildPlanTable`. */
    fun rebuildPlan(schema: Identifier): Table {
        val table = Table(name(schema, REBUILD_PLAN))
        table.addColumn("shard_name", "varchar").notNull().asPrimaryKey()
        table.addColumn("tenant_id", "varchar").notNull().asPrimaryKey()
        table.addColumn("ceiling", "bigint").notNull()
        table.addColumn("total", "bigint").notNull().defaultValueByExpression("0")
        table.addColumn("completed", "bigint").notNull().defaultValueByExpression("0")
        table.addColumn("failed", "bigint").notNull().defaultValueByExpression("0")
        table.addColumn("status", "varchar(20)").notNull()
        table.addColumn("started_at", TIMESTAMPTZ).notNull().defaultValueByExpression(TRANSACTION_TIMESTAMP)
        table.addColumn("last_page_at", TIMESTAMPTZ).allowNulls()
        table.primaryKeyName = "pk_mt_rebuild_plan"
        return table
    }

    /** Marten's `RebuildQueueTable`. */
    fun rebuildQueue(schema: Identifier): Table {
        val table = Table(name(schema, REBUILD_QUEUE))
        table.addColumn("shard_name", "varchar").notNull().asPrimaryKey()
        table.addColumn("tenant_id", "varchar").notNull().asPrimaryKey()
        table.addColumn("ordinal", "bigint").notNull().asPrimaryKey()
        table.addColumn("stream_id", "varchar").notNull()
        table.addColumn("status", "varchar(20)").notNull().defaultValueByString("pending")
        table.addColumn("attempts", "integer").notNull().defaultValueByExpression("0")
        table.addColumn("last_error", "text").allowNulls()
        table.primaryKeyName = "pk_mt_rebuild_queue"
        return table
    }

    /** Marten's `ParkedIdentitiesTable`. */
    fun parkedIdentities(schema: Identifier): Table {
        val table = Table(name(schema, PARKED_IDENTITIES))
        table.addColumn("projection_name", "varchar").notNull().asPrimaryKey()
        table.addColumn("projection_version", "integer").notNull().asPrimaryKey()
        table.addColumn("shard_key", "varchar").notNull().asPrimaryKey()
        table.addColumn("tenant_id", "varchar").notNull().asPrimaryKey()
        table.addColumn("identity", "varchar").notNull().asPrimaryKey()
        table.addColumn("identity_type", "varchar(20)").notNull()
        table.addColumn("first_failing_seq", "bigint").notNull()
        table.addColumn("resume_after", "bigint").notNull()
        table.addColumn("failure_category", "varchar(50)").notNull()
        table.addColumn("exception_type", "varchar").allowNulls()
        table.addColumn("exception_message", "text").allowNulls()
        table.addColumn("event_type", "varchar").allowNulls()
        table.addColumn("event_id", "uuid").allowNulls()
        table.addColumn("failing_stream", "varchar").allowNulls()
        table.addColumn("parked_at", TIMESTAMPTZ).notNull().defaultValueByExpression(TRANSACTION_TIMESTAMP)
        table.addColumn("replay_attempts", "integer").notNull().defaultValueByExpression("0")
        table.addColumn("last_attempt_at", TIMESTAMPTZ).allowNulls()
        table.addColumn("last_attempt_error", "text").allowNulls()
        table.addColumn("requested_action", "varchar(20)").allowNulls()
        table.addColumn("requested_at", TIMESTAMPTZ).allowNulls()
        table.primaryKeyName = "pk_mt_parked_identities"
        return table
    }

    /** Marten's `EventProgressionSkippingTable` (`mt_high_water_skips`). */
    fun highWaterSkips(schema: Identifier): Table {
        val table = Table(name(schema, HIGH_WATER_SKIPS))
        table.addColumn("ending_sequence", "bigint").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").defaultValueByString("").notNull().asPrimaryKey()
        table.addColumn("starting_sequence", "bigint").notNull()
        table.addColumn("timestamp", TIMESTAMPTZ).defaultValueByExpression(TRANSACTION_TIMESTAMP)
        table.addColumn("reason", "varchar").allowNulls()
        table.addColumn("gaps", "bigint[]").allowNulls()
        table.addColumn("closed_at", TIMESTAMPTZ).allowNulls()
        table.indexes.add(IndexDefinition("idx_mt_high_water_skips_open").also {
            it.columns = listOf("closed_at")
            it.predicate = "closed_at is null"
        })
        return table
    }

    /** Marten's `LateEventsTable` (`mt_high_water_late_events`). */
    fun lateEvents(schema: Identifier): Table {
        val table = Table(name(schema, LATE_EVENTS))
        table.addColumn("seq_id", "bigint").asPrimaryKey()
        table.addColumn("tenant_id", "varchar").notNull().asPrimaryKey()
        table.addColumn("stream_id", "varchar").notNull()
        table.addColumn("event_type", "varchar").notNull()
        table.addColumn("skip_starting_sequence", "bigint").notNull()
        table.addColumn("skip_ending_sequence", "bigint").notNull()
        table.addColumn("skip_reason", "varchar").allowNulls()
        table.addColumn("detected_at", TIMESTAMPTZ).defaultValueByExpression(TRANSACTION_TIMESTAMP)
        table.addColumn("repaired_projections", "varchar[]").allowNulls()
        return table
    }
}
